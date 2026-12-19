// Copyright 2026 The Bazel Authors. All rights reserved.
//
// Licensed under the Apache License, Version 2.0 (the "License");
// you may not use this file except in compliance with the License.
// You may obtain a copy of the License at
//
//    http://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing, software
// distributed under the License is distributed on an "AS IS" BASIS,
// WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
// See the License for the specific language governing permissions and
// limitations under the License.
package com.google.devtools.build.lib.remote.grpc;

import static com.google.common.base.Preconditions.checkArgument;
import static com.google.common.util.concurrent.Futures.immediateFailedFuture;
import static com.google.common.util.concurrent.Futures.immediateVoidFuture;
import static com.google.common.util.concurrent.MoreExecutors.directExecutor;

import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.SettableFuture;
import com.google.devtools.build.lib.concurrent.ThreadSafety.ThreadSafe;
import java.io.Closeable;
import java.util.LinkedHashSet;
import javax.annotation.concurrent.GuardedBy;

/** Limits concurrent RPCs. New arrivals can claim a free permit during a waiter's callback. */
@ThreadSafe
final class AsyncSemaphore implements Closeable {
  // Insertion order for grants, constant-time removal on cancellation.
  @GuardedBy("this")
  private final LinkedHashSet<SettableFuture<Void>> waiters = new LinkedHashSet<>();

  @GuardedBy("this")
  private int permits;

  @GuardedBy("this")
  private boolean draining;

  @GuardedBy("this")
  private boolean closed; // Implies permits == 0; subsequent releases are ignored.

  AsyncSemaphore(int permits) {
    checkArgument(permits >= 0);
    this.permits = permits;
  }

  synchronized boolean tryAcquire() {
    if (permits == 0) {
      return false;
    }
    permits--;
    return true;
  }

  /**
   * Success obliges the caller to release once. Cancelling a pending acquisition takes no permit.
   */
  synchronized ListenableFuture<Void> acquire() {
    if (tryAcquire()) {
      return immediateVoidFuture();
    }
    if (closed) {
      return immediateFailedFuture(new IllegalStateException("closed"));
    }
    var waiter = SettableFuture.<Void>create();
    waiters.add(waiter);
    waiter.addListener(
        () -> {
          if (waiter.isCancelled()) {
            synchronized (this) {
              waiters.remove(waiter);
            }
          }
        },
        directExecutor());
    return waiter;
  }

  void release() {
    synchronized (this) {
      if (closed) {
        return;
      }
      permits++;
      if (draining || waiters.isEmpty()) {
        return;
      }
      draining = true;
    }
    drain(/* closing= */ false);
  }

  @Override
  public void close() {
    synchronized (this) {
      if (closed) {
        return;
      }
      closed = true;
      permits = 0;
    }
    // Fail pending acquisitions even if a granted waiter's callback is still running.
    drain(/* closing= */ true);
  }

  private void drain(boolean closing) {
    Error listenerFailure = null;
    while (true) {
      SettableFuture<Void> waiter;
      synchronized (this) {
        if (waiters.isEmpty() || (!closing && !tryAcquire())) {
          draining = false;
          break;
        }
        waiter = waiters.removeFirst();
      }

      // Direct listeners may return capacity immediately. The current loop will grant it.
      try {
        if (closing) {
          waiter.setException(new IllegalStateException("closed"));
        } else if (!waiter.set(null)) {
          release(); // Cancelled after dequeue.
        }
      } catch (Error e) {
        // Don't strand other waiters if a direct listener throws.
        listenerFailure = e;
      }
    }
    if (listenerFailure != null) {
      throw listenerFailure;
    }
  }
}
