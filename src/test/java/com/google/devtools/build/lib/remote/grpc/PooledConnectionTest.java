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

import static com.google.common.truth.Truth.assertThat;
import static com.google.common.util.concurrent.Futures.catching;
import static com.google.common.util.concurrent.Futures.getDone;
import static com.google.common.util.concurrent.Futures.immediateFuture;
import static com.google.common.util.concurrent.Futures.transform;
import static com.google.common.util.concurrent.MoreExecutors.directExecutor;
import static java.util.concurrent.Future.State.SUCCESS;
import static org.junit.Assert.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import com.google.common.util.concurrent.AsyncFunction;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.SettableFuture;
import com.google.devtools.build.lib.remote.util.RxNoGlobalErrorsRule;
import io.reactivex.rxjava3.core.Single;
import io.reactivex.rxjava3.subjects.SingleSubject;
import java.io.IOException;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.Rule;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** Permit ownership and channel lifetime with a single pooled connection. */
@RunWith(JUnit4.class)
public final class PooledConnectionTest {
  @Rule public final RxNoGlobalErrorsRule rxNoGlobalErrorsRule = new RxNoGlobalErrorsRule();

  private static final AsyncFunction<Connection, String> RPC = conn -> immediateFuture("done");

  private final Connection connection = mock(Connection.class);
  private final SingleSubject<Connection> handshake = SingleSubject.create();

  @Test
  public void completionListenerCanImmediatelyStartNextRpc() throws Exception {
    var pool = new DynamicConnectionPool<>(Single.just(connection), 1, 1);
    var reply = SettableFuture.<String>create();
    var active = pool.withConnection(conn -> reply);
    var listener = transform(active, unused -> pool.withConnection(RPC).state(), directExecutor());

    reply.set("done");

    assertThat(getDone(listener)).isEqualTo(SUCCESS);
  }

  @Test
  public void failureListenerCanRetryWhenStartingRpcThrows() throws Exception {
    var pool = new DynamicConnectionPool<>(handshake, 1, 1);
    var failed =
        pool.withConnection(
            conn -> {
              throw new IOException();
            });
    var retry =
        catching(
            failed,
            IOException.class,
            unused -> pool.withConnection(RPC).state(),
            directExecutor());

    handshake.onSuccess(connection);

    assertThat(getDone(retry)).isEqualTo(SUCCESS);
  }

  @Test
  public void cancellationSkipsQueuedWorkAndStopsActiveWorkBeforeReusingSlot() throws Exception {
    var pool = new DynamicConnectionPool<>(Single.just(connection), 1, 1);
    var reply = SettableFuture.<String>create();
    var active = pool.withConnection(conn -> reply);
    var queuedWork = new AtomicBoolean();
    var queued =
        pool.withConnection(
            conn -> {
              queuedWork.set(true);
              return immediateFuture("queued");
            });
    assertThat(queued.cancel(false)).isTrue();
    var next = pool.withConnection(conn -> immediateFuture(reply.isCancelled()));

    active.cancel(true);

    assertThat(getDone(next)).isTrue();
    assertThat(queuedWork.get()).isFalse();
  }

  @Test
  public void cancellationInsideOperationHoldsSlotUntilReturnedWorkIsCancelled() throws Exception {
    var pool = new DynamicConnectionPool<>(handshake, 1, 1);
    var reply = SettableFuture.<String>create();
    var first = new AtomicReference<ListenableFuture<String>>();
    first.set(
        pool.withConnection(
            conn -> {
              first.get().cancel(true);
              return reply;
            }));
    var next = pool.withConnection(conn -> immediateFuture(reply.isCancelled()));

    handshake.onSuccess(connection);

    assertThat(getDone(next)).isTrue();
  }

  @Test
  public void handshakeRemainsSharedAcrossCancellations() throws Exception {
    var attempts = new AtomicInteger();
    var connect = handshake.doOnSubscribe(unused -> attempts.incrementAndGet());
    var pool = new DynamicConnectionPool<>(connect, 2, 1);
    var first = pool.withConnection(RPC);
    var second = pool.withConnection(RPC);

    first.cancel(false);
    assertThat(second.isDone()).isFalse();
    second.cancel(false);
    assertThat(handshake.hasObservers()).isTrue();

    var active = pool.withConnection(conn -> SettableFuture.create());
    var next = pool.withConnection(RPC);
    handshake.onSuccess(connection);
    assertThat(getDone(next)).isEqualTo("done");
    assertThat(attempts.get()).isEqualTo(1);
    active.cancel(false);
  }

  @Test
  public void cancellingAsPermitArrivesReturnsPermitExactlyOnce() throws Exception {
    var waiting = new AtomicReference<ListenableFuture<String>>();
    var setups =
        List.of(
                handshake,
                Single.fromCallable(
                    () -> {
                      waiting.get().cancel(true);
                      return connection;
                    }))
            .iterator();
    var pool = new DynamicConnectionPool<>(Single.defer(setups::next), 1, 1);
    var first = pool.withConnection(RPC);
    waiting.set(pool.withConnection(RPC));

    // Returning the first permit wakes the second request, which cancels during its setup.
    var failure = new IOException();
    handshake.onError(failure);

    assertThat(assertThrows(ExecutionException.class, () -> getDone(first)))
        .hasCauseThat()
        .isSameInstanceAs(failure);
    assertThat(waiting.get().isCancelled()).isTrue();
    var reply = SettableFuture.<String>create();
    assertOneSlot(pool, pool.withConnection(conn -> reply), reply);
  }

  @Test
  public void cancellingFailedCallerFromNextRpcDoesNotAddSlot() throws Exception {
    var setups = List.of(handshake, Single.just(connection)).iterator();
    var pool = new DynamicConnectionPool<>(Single.defer(setups::next), 1, 1);
    var first = pool.withConnection(RPC);
    var reply = SettableFuture.<String>create();
    var second =
        pool.withConnection(
            conn -> {
              first.cancel(true);
              return reply;
            });

    handshake.onError(new IOException());

    assertOneSlot(pool, second, reply);
  }

  private static void assertOneSlot(
      DynamicConnectionPool<Connection> pool,
      ListenableFuture<String> active,
      SettableFuture<String> reply)
      throws Exception {
    var next = pool.withConnection(RPC);
    assertThat(next.isDone()).isFalse();
    reply.set("active");
    assertThat(getDone(active)).isEqualTo("active");
    assertThat(getDone(next)).isEqualTo("done");
  }

  @Test
  public void permitReservedBeforeCloseCannotOpenChannelAfterClose() throws IOException {
    var attempts = new AtomicInteger();
    var single =
        new PooledConnection<>(handshake.doOnSubscribe(unused -> attempts.incrementAndGet()), 1);
    var reserved = single.permits.acquire();

    single.close();

    assertClosed(single.start(reserved, RPC));
    assertThat(attempts.get()).isEqualTo(0);
  }

  @Test
  public void closeDuringDeliveryDiscardsChannel() {
    var pool = new AtomicReference<DynamicConnectionPool<Connection>>();
    var connect = handshake.doOnSuccess(unused -> pool.get().close());
    pool.set(new DynamicConnectionPool<>(connect, 1, 1));
    var result = pool.get().withConnection(RPC);

    handshake.onSuccess(connection);

    assertClosed(result);
    verify(connection).discard();
  }

  private static void assertClosed(ListenableFuture<?> result) {
    assertThat(assertThrows(ExecutionException.class, () -> getDone(result)))
        .hasCauseThat()
        .isInstanceOf(IllegalStateException.class);
  }
}
