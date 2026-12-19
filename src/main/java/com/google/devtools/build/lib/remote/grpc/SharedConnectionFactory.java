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

import com.google.common.annotations.VisibleForTesting;
import com.google.common.io.Closer;
import com.google.devtools.build.lib.concurrent.ThreadSafety.ThreadSafe;
import io.grpc.CallOptions;
import io.grpc.ClientCall;
import io.grpc.ForwardingClientCall.SimpleForwardingClientCall;
import io.grpc.ForwardingClientCallListener.SimpleForwardingClientCallListener;
import io.grpc.Metadata;
import io.grpc.MethodDescriptor;
import io.grpc.Status;
import io.netty.channel.unix.Errors;
import io.reactivex.rxjava3.core.Single;
import io.reactivex.rxjava3.core.SingleObserver;
import io.reactivex.rxjava3.disposables.Disposable;
import io.reactivex.rxjava3.disposables.SerialDisposable;
import io.reactivex.rxjava3.observers.DisposableSingleObserver;
import io.reactivex.rxjava3.subjects.AsyncSubject;
import java.io.Closeable;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;
import javax.annotation.Nullable;
import javax.annotation.concurrent.GuardedBy;

/**
 * A {@link ConnectionPool} that creates one connection using provided {@link ConnectionFactory} and
 * shares the connection upto {@code maxConcurrency}.
 *
 * <p>This is useful if underlying connection maintains a connection pool internally. (such as
 * {@code Channel} in gRPC)
 *
 * <p>Connections must be closed with {@link Connection#close()} in order to be reused later.
 */
@ThreadSafe
public class SharedConnectionFactory implements ConnectionPool {
  private final TokenBucket<Integer> tokenBucket;
  private final ConnectionFactory factory;
  private final Predicate<Throwable> fatalErrorPredicate;

  @Nullable
  @GuardedBy("this")
  private Single<Connection> current;

  @Nullable
  @GuardedBy("this")
  private ConnectionAttempt pending;

  @Nullable // Detached at close.
  @GuardedBy("this")
  private Closer ownedConnections = Closer.create();

  /**
   * Publishes the outcome to borrowers only after the pool has taken ownership. A borrower can
   * cancel at any time, including from inside the callback that delivers the connection.
   */
  private final class ConnectionAttempt extends DisposableSingleObserver<Connection>
      implements Closeable {
    // Unlike SingleSubject, AsyncSubject skips delivery to an already disposed borrower.
    private final AsyncSubject<Connection> result = AsyncSubject.create();
    private final Single<Connection> shared = Single.fromObservable(result);

    @Override
    public void onSuccess(Connection connection) {
      if (finishCreation(this, connection)) {
        result.onNext(connection);
        result.onComplete();
      } else {
        // close() won the race after the factory committed to delivering this connection.
        connection.discard();
      }
    }

    @Override
    public void onError(Throwable error) {
      if (finishCreation(this, /* connection= */ null)) {
        result.onError(error);
      }
    }

    @Override
    public void close() {
      dispose();
      result.onError(new IllegalStateException("closed"));
    }
  }

  public SharedConnectionFactory(ConnectionFactory factory, int maxConcurrency) {
    this(factory, maxConcurrency, SharedConnectionFactory::isFatalError);
  }

  @VisibleForTesting
  SharedConnectionFactory(
      ConnectionFactory factory, int maxConcurrency, Predicate<Throwable> fatalErrorPredicate) {
    this.factory = factory;

    List<Integer> initialTokens = new ArrayList<>(maxConcurrency);
    for (int i = 0; i < maxConcurrency; ++i) {
      initialTokens.add(i);
    }
    this.tokenBucket = new TokenBucket<>(initialTokens);
    this.fatalErrorPredicate = fatalErrorPredicate;
  }

  @Override
  public void close() throws IOException {
    Closer toClose;
    synchronized (this) {
      toClose = ownedConnections;
      if (toClose == null) {
        return;
      }
      toClose.register(pending);
      pending = null;
      current = null;
      ownedConnections = null;
    }
    try (toClose) {
      tokenBucket.close();
    }
  }

  private Single<Connection> acquireConnection() {
    ConnectionAttempt creation;
    synchronized (this) {
      if (ownedConnections == null) {
        return Single.error(new IllegalStateException("closed"));
      }
      if (current != null) {
        return current;
      }
      creation = new ConnectionAttempt();
      pending = creation;
      current = creation.shared;
    }
    // close() can dispose this observer even while the factory is still creating the channel.
    Single.defer(factory::create).subscribe(creation);
    return creation.shared;
  }

  private synchronized boolean finishCreation(
      ConnectionAttempt creation, @Nullable Connection connection) {
    if (creation != pending) {
      return false;
    }
    pending = null;
    if (connection == null) {
      current = null;
    } else {
      ownedConnections.register(connection);
    }
    return true;
  }

  private synchronized void retire(Single<Connection> failed) {
    if (current == failed) {
      // Other borrowers can still have RPCs in flight. Let the pool close this connection.
      current = null;
    }
  }

  /**
   * Reuses the underlying {@link Connection} and wait for it to be released if is exceeding {@code
   * maxConcurrency}.
   */
  @Override
  public Single<SharedConnection> create() {
    return new Single<>() {
      @Override
      protected void subscribeActual(SingleObserver<? super SharedConnection> observer) {
        tokenBucket.acquireToken().subscribe(new ConnectionCreation(observer));
      }
    };
  }

  /**
   * Creates a connection with the token it receives. Unlike {@code flatMap(this::createWithToken)},
   * it subscribes to the creation even if it has been disposed in the meantime, so that the
   * subscription, which is disposed right away, returns the token.
   */
  private final class ConnectionCreation implements SingleObserver<Integer> {
    private final SingleObserver<? super SharedConnection> downstream;
    private final SerialDisposable disposable = new SerialDisposable();

    ConnectionCreation(SingleObserver<? super SharedConnection> downstream) {
      this.downstream = downstream;
    }

    @Override
    public void onSubscribe(Disposable d) {
      disposable.replace(d);
      downstream.onSubscribe(disposable);
    }

    @Override
    public void onSuccess(Integer token) {
      createWithToken(token)
          .subscribe(
              new SingleObserver<SharedConnection>() {
                @Override
                public void onSubscribe(Disposable d) {
                  disposable.replace(d);
                }

                @Override
                public void onSuccess(SharedConnection connection) {
                  downstream.onSuccess(connection);
                }

                @Override
                public void onError(Throwable e) {
                  downstream.onError(e);
                }
              });
    }

    @Override
    public void onError(Throwable e) {
      downstream.onError(e);
    }
  }

  /**
   * Non-blocking variant of {@link #create()} that eagerly reserves a permit, returning {@code
   * null} if the connection is at capacity. The returned {@link Single} must be subscribed, or the
   * reserved permit leaks.
   */
  @Nullable
  Single<SharedConnection> tryCreate() {
    Integer token = tokenBucket.tryAcquireToken();
    if (token == null) {
      return null;
    }
    return Single.defer(() -> createWithToken(token));
  }

  private Single<SharedConnection> createWithToken(int token) {
    var shared = acquireConnection();
    return shared
        .doOnError(ignored -> tokenBucket.addToken(token))
        .doOnDispose(() -> tokenBucket.addToken(token))
        .map(
            conn ->
                new SharedConnection(
                    conn,
                    /* onClose= */ () -> tokenBucket.addToken(token),
                    fatalErrorPredicate,
                    /* onFatalError= */ () -> retire(shared)));
  }

  /** Returns current number of available connections. */
  public int numAvailableConnections() {
    return tokenBucket.size();
  }

  /** A {@link Connection} which wraps an underlying connection and is shared between consumers. */
  public static class SharedConnection implements Connection {
    private final Connection connection;
    private final Runnable onClose;
    private final Predicate<Throwable> fatalErrorPredicate;
    private final Runnable onFatalError;

    public SharedConnection(
        Connection connection,
        Runnable onClose,
        Predicate<Throwable> fatalErrorPredicate,
        Runnable onFatalError) {
      this.connection = connection;
      this.onClose = onClose;
      this.fatalErrorPredicate = fatalErrorPredicate;
      this.onFatalError = onFatalError;
    }

    @Override
    public <ReqT, RespT> ClientCall<ReqT, RespT> call(
        MethodDescriptor<ReqT, RespT> method, CallOptions options) {
      return new SimpleForwardingClientCall<>(connection.call(method, options)) {
        @Override
        public void start(Listener<RespT> responseListener, Metadata headers) {
          super.start(
              new SimpleForwardingClientCallListener<>(responseListener) {
                @Override
                public void onClose(Status status, Metadata trailers) {
                  if (fatalErrorPredicate.test(status.getCause())) {
                    onFatalError.run();
                  }
                  super.onClose(status, trailers);
                }
              },
              headers);
        }
      };
    }

    @Override
    public void discard() {
      onClose.run();
    }

    /** Returns the underlying connection this shared connection built on */
    public Connection getUnderlyingConnection() {
      return connection;
    }
  }

  private static boolean isFatalError(@Nullable Throwable t) {
    // A low-level netty error indicates that the connection is fundamentally broken
    // and should not be reused for retries.
    return t instanceof Errors.NativeIoException;
  }
}
