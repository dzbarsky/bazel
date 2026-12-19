// Copyright 2021 The Bazel Authors. All rights reserved.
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

import static com.google.common.base.Preconditions.checkNotNull;
import static com.google.common.util.concurrent.Futures.immediateCancelledFuture;
import static com.google.common.util.concurrent.Futures.immediateFailedFuture;
import static com.google.common.util.concurrent.Futures.immediateFuture;
import static com.google.common.util.concurrent.Futures.transformAsync;
import static com.google.common.util.concurrent.MoreExecutors.directExecutor;
import static java.util.concurrent.Future.State.SUCCESS;

import com.google.common.util.concurrent.AbstractFuture;
import com.google.common.util.concurrent.AsyncFunction;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.devtools.build.lib.concurrent.ThreadSafety.ThreadSafe;
import com.google.devtools.build.lib.remote.util.RxFutures;
import io.reactivex.rxjava3.core.Single;
import io.reactivex.rxjava3.exceptions.Exceptions;
import io.reactivex.rxjava3.observers.DisposableSingleObserver;
import io.reactivex.rxjava3.subjects.SingleSubject;
import java.io.Closeable;
import java.io.IOException;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.annotation.Nullable;
import javax.annotation.concurrent.GuardedBy;

/** Limits the number of concurrent operations on one lazily established connection. */
@ThreadSafe
final class PooledConnection<C extends Connection> implements Closeable {
  final AsyncSemaphore permits;
  private final Runnable releasePermit;
  private final Single<? extends C> connect;

  @GuardedBy("this")
  private boolean closed;

  @Nullable
  @GuardedBy("this")
  private ConnectionAttempt current;

  private final class ConnectionAttempt extends DisposableSingleObserver<C> implements Closeable {
    // Disposing a waiter unlinks it even if the handshake is still stuck.
    private final SingleSubject<C> result = SingleSubject.create();

    // Cache the completed future for subsequent calls on this connection.
    @Nullable private ListenableFuture<C> established;

    @Override
    public void onSuccess(C conn) {
      if (finishCreation(this, conn)) {
        result.onSuccess(conn);
      } else {
        // close() won the race after the factory committed to delivering this connection.
        conn.discard();
      }
    }

    @Override
    public void onError(Throwable error) {
      if (finishCreation(this, /* conn= */ null)) {
        result.onError(error);
      }
    }

    @Override
    public void close() throws IOException {
      if (established != null) {
        established.resultNow().close();
      } else {
        dispose();
        result.onError(new IllegalStateException("closed"));
      }
    }
  }

  PooledConnection(Single<? extends C> connect, int maxConcurrency) {
    this.connect = connect;
    this.permits = new AsyncSemaphore(maxConcurrency);
    this.releasePermit = permits::release;
  }

  @Override
  public void close() throws IOException {
    ConnectionAttempt attempt;
    synchronized (this) {
      if (closed) {
        return;
      }
      closed = true;
      attempt = current;
      current = null;
    }
    try (attempt) {
      permits.close();
    }
  }

  private ListenableFuture<C> acquireConnection() {
    ConnectionAttempt attempt;
    boolean start;
    synchronized (this) {
      if (closed) {
        return immediateFailedFuture(new IllegalStateException("closed"));
      }
      start = current == null;
      if (start) {
        current = new ConnectionAttempt();
      } else if (current.established != null) {
        return current.established;
      }
      attempt = current;
    }
    if (start) {
      connect.subscribe(attempt);
    }
    return RxFutures.toListenableFuture(attempt.result);
  }

  private synchronized boolean finishCreation(ConnectionAttempt attempt, @Nullable C conn) {
    if (attempt != current) {
      return false;
    }
    if (conn == null) {
      current = null;
    } else {
      attempt.established = immediateFuture(conn);
    }
    return true;
  }

  <T> ListenableFuture<T> start(ListenableFuture<Void> permit, AsyncFunction<C, T> operation) {
    var ready =
        permit.state() == SUCCESS
            ? acquireConnection()
            : transformAsync(permit, unused -> acquireConnection(), directExecutor());
    if (ready.state() == SUCCESS) {
      return execute(ready.resultNow(), operation);
    }

    // Hand the permit to execute() if it starts. Until then, setup owns the permit.
    var inSetup = new AtomicBoolean(true);
    var result =
        transformAsync(
            ready,
            conn ->
                inSetup.getAndSet(false) ? execute(conn, operation) : immediateCancelledFuture(),
            directExecutor());
    return releasing(
        result,
        () -> {
          if (inSetup.getAndSet(false)) {
            permit.cancel(false);
            if (permit.state() == SUCCESS) {
              permits.release();
            }
          }
        });
  }

  private <T> ListenableFuture<T> execute(C conn, AsyncFunction<C, T> operation) {
    ListenableFuture<T> rpc;
    try {
      rpc = checkNotNull(operation.apply(conn));
    } catch (Exception | Error e) {
      permits.release();
      Exceptions.throwIfFatal(e);
      return e instanceof CancellationException
          ? immediateCancelledFuture()
          : immediateFailedFuture(e);
    }
    return releasing(rpc, releasePermit);
  }

  // Release after the input finishes, before notifying listeners that might borrow again.
  private static <T> ListenableFuture<T> releasing(ListenableFuture<T> input, Runnable release) {
    // Even a completed gRPC future can still reference the channel. Return a detached result.
    var result = new CallResult<>(input);
    input.addListener(
        () -> {
          try {
            release.run();
          } finally {
            result.forwardResult(input);
          }
        },
        directExecutor());
    return result;
  }

  private static final class CallResult<T> extends AbstractFuture<T> {
    @Nullable private ListenableFuture<T> input;

    CallResult(ListenableFuture<T> input) {
      this.input = input;
    }

    void forwardResult(ListenableFuture<T> completed) {
      setFuture(completed);
    }

    @Override
    protected void afterDone() {
      var toCancel = input;
      input = null;
      if (isCancelled()) {
        // gRPC sends wire cancellation only from its future's interruptTask().
        checkNotNull(toCancel).cancel(true);
      }
    }
  }
}
