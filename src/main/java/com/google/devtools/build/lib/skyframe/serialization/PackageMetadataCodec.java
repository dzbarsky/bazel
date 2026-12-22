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
package com.google.devtools.build.lib.skyframe.serialization;

import static com.google.devtools.build.lib.cmdline.PackageIdentifier.packageIdentifierCodec;

import com.google.devtools.build.lib.cmdline.RepositoryMapping;
import com.google.devtools.build.lib.packages.Package.ConfigSettingVisibilityPolicy;
import com.google.devtools.build.lib.packages.Package.Metadata;
import com.google.devtools.build.lib.vfs.RootedPath;
import com.google.protobuf.CodedInputStream;
import com.google.protobuf.CodedOutputStream;
import java.io.IOException;

/** Stores each package inline in its containing nested set and shares repository mappings. */
final class PackageMetadataCodec extends DeferredObjectCodec<Metadata> {
  private static final MappingCodec MAPPING_CODEC = new MappingCodec();

  @Override
  public Class<Metadata> getEncodedClass() {
    return Metadata.class;
  }

  @Override
  public boolean autoRegister() {
    return false;
  }

  @Override
  public void serialize(SerializationContext context, Metadata pkg, CodedOutputStream out)
      throws SerializationException, IOException {
    context.serializeLeaf(pkg.packageIdentifier(), packageIdentifierCodec(), out);
    context.serialize(pkg.buildFilename(), out);
    context.putSharedValue(pkg.repositoryMapping(), MAPPING_CODEC, out);
    context.serialize(pkg.associatedModuleName(), out);
    context.serialize(pkg.associatedModuleVersion(), out);
    context.serialize(pkg.configSettingVisibilityPolicy(), out);
    out.writeBoolNoTag(pkg.succinctTargetNotFoundErrors());
  }

  @Override
  public DeferredValue<Metadata> deserializeDeferred(
      AsyncDeserializationContext context, CodedInputStream in)
      throws SerializationException, IOException {
    var builder =
        Metadata.builder().packageIdentifier(context.deserializeLeaf(in, packageIdentifierCodec()));
    context.deserialize(in, builder, (b, v) -> b.buildFilename((RootedPath) v));
    context.getSharedValue(
        in, MAPPING_CODEC, builder, (b, v) -> b.repositoryMapping((RepositoryMapping) v));
    context.deserialize(in, builder, (b, v) -> b.associatedModuleName((String) v));
    context.deserialize(in, builder, (b, v) -> b.associatedModuleVersion((String) v));
    context.deserialize(
        in, builder, (b, v) -> b.configSettingVisibilityPolicy((ConfigSettingVisibilityPolicy) v));
    builder.succinctTargetNotFoundErrors(in.readBool());
    return builder::build;
  }

  /** Uses the registered codec for the concrete mapping type within a shared blob. */
  private static final class MappingCodec extends DeferredObjectCodec<RepositoryMapping> {
    @Override
    public boolean autoRegister() {
      return false;
    }

    @Override
    public Class<RepositoryMapping> getEncodedClass() {
      return RepositoryMapping.class;
    }

    @Override
    public void serialize(
        SerializationContext context, RepositoryMapping mapping, CodedOutputStream out)
        throws SerializationException, IOException {
      context.serialize(mapping, out);
    }

    @Override
    public DeferredValue<RepositoryMapping> deserializeDeferred(
        AsyncDeserializationContext context, CodedInputStream in)
        throws SerializationException, IOException {
      var result = SimpleDeferredValue.<RepositoryMapping>create();
      context.deserialize(in, result, SimpleDeferredValue::set);
      return result;
    }
  }
}
