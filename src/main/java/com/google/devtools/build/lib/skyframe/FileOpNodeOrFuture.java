// Copyright 2024 The Bazel Authors. All rights reserved.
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
package com.google.devtools.build.lib.skyframe;

import com.google.devtools.build.lib.concurrent.SettableFutureKeyedValue;
import com.google.devtools.build.skyframe.SkyKey;
import com.google.protobuf.ByteString;
import java.util.Objects;
import java.util.function.BiConsumer;
import javax.annotation.Nullable;

/**
 * The result of walking a Skyframe entry's dependencies. A shareable entry can be invalidated by
 * a possibly empty set of file system operations. The result may arrive asynchronously.
 */
@SuppressWarnings("InterfaceWithOnlyStatics") // sealed hierarchy root
public sealed interface FileOpNodeOrFuture
    permits FileOpNodeOrFuture.FileOpNodeResult, FileOpNodeOrFuture.FutureFileOpNode {

  /** Describes whether and how file changes can invalidate a cached value. */
  sealed interface FileOpNodeResult extends FileOpNodeOrFuture
      permits FileOpNodeOrEmpty, Unshareable {}

  /** A possibly empty set of file system dependencies. */
  sealed interface FileOpNodeOrEmpty extends FileOpNodeResult permits EmptyFileOpNode, FileOpNode {}

  /** The value also depends on local analysis state that file invalidation cannot represent. */
  enum Unshareable implements FileOpNodeResult {
    INSTANCE;
  }

  /** A non-empty set of filesystem operations. */
  sealed interface FileOpNode extends FileOpNodeOrEmpty
      permits FileKey, DirectoryListingKey, AbstractNestedFileOpNodes, RemoteFileOpNode {}

  /** Empty set of filesystem dependencies. */
  enum EmptyFileOpNode implements FileOpNodeOrEmpty {
    EMPTY_FILE_OP_NODE;
  }

  /** Represents the invalidation data of a downloaded node. */
  public static final class RemoteFileOpNode implements FileOpNode {
    private final ByteString fingerprint;
    private volatile Object serializationScratch;

    public RemoteFileOpNode(ByteString fingerprint) {
      this.fingerprint = fingerprint;
    }

    public ByteString fingerprint() {
      return fingerprint;
    }

    @Nullable
    public Object getSerializationScratch() {
      return serializationScratch;
    }

    public void setSerializationScratch(Object value) {
      this.serializationScratch = value;
    }

    @Override
    public boolean equals(Object obj) {
      if (this == obj) {
        return true;
      }
      if (!(obj instanceof RemoteFileOpNode other)) {
        return false;
      }
      return Objects.equals(this.fingerprint, other.fingerprint);
    }

    @Override
    public int hashCode() {
      return Objects.hashCode(fingerprint);
    }

    @Override
    public String toString() {
      return "RemoteFileOpNode[fingerprint=" + fingerprint + "]";
    }
  }

  /** The in-flight computation of a {@link FileOpNodeResult}. */
  static final class FutureFileOpNode
      extends SettableFutureKeyedValue<FutureFileOpNode, SkyKey, FileOpNodeResult>
      implements FileOpNodeOrFuture {
    public FutureFileOpNode(SkyKey key, BiConsumer<SkyKey, FileOpNodeResult> consumer) {
      super(key, consumer);
    }
  }
}
