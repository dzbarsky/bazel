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

import static com.google.common.base.Preconditions.checkNotNull;

import com.google.devtools.build.lib.actions.ActionLookupData;
import com.google.devtools.build.lib.actions.ActionLookupKey;
import com.google.devtools.build.lib.actions.ActionLookupSummaryKey;
import com.google.devtools.build.lib.actions.Artifact;
import com.google.devtools.build.lib.analysis.AspectValue;
import com.google.devtools.build.lib.analysis.ConfiguredObjectValue;
import com.google.devtools.build.lib.clock.BlazeClock;
import com.google.devtools.build.lib.cmdline.Label;
import com.google.devtools.build.lib.rules.genquery.GenAqueryDirectoryInfo;
import com.google.devtools.build.lib.skyframe.AspectKeyCreator.AspectKey;
import com.google.devtools.build.lib.skyframe.serialization.DependOnFutureShim.DefaultDependOnFutureShim;
import com.google.devtools.build.lib.skyframe.serialization.DeserializedSkyValue;
import com.google.devtools.build.lib.skyframe.serialization.SerializationException;
import com.google.devtools.build.lib.skyframe.serialization.SkyValueRetriever;
import com.google.devtools.build.lib.skyframe.serialization.SkyValueRetriever.NoCachedData;
import com.google.devtools.build.lib.skyframe.serialization.SkyValueRetriever.Restart;
import com.google.devtools.build.lib.skyframe.serialization.SkyValueRetriever.RetrievalContext;
import com.google.devtools.build.lib.skyframe.serialization.SkyValueRetriever.RetrievalResult;
import com.google.devtools.build.lib.skyframe.serialization.SkyValueRetriever.RetrievedValue;
import com.google.devtools.build.lib.skyframe.serialization.analysis.AnalysisCacheEntry;
import com.google.devtools.build.lib.skyframe.serialization.analysis.AnalysisValueWithMtsv;
import com.google.devtools.build.lib.skyframe.serialization.analysis.RemoteAnalysisCacheClient;
import com.google.devtools.build.lib.skyframe.serialization.analysis.SkycacheReaderDepsProvider;
import com.google.devtools.build.lib.skyframe.serialization.analysis.SkycacheUploadClient;
import com.google.devtools.build.lib.skyframe.serialization.analysis.proto.MissReason;
import com.google.devtools.build.skyframe.SkyFunction.Environment;
import com.google.devtools.build.skyframe.SkyKey;
import com.google.devtools.build.skyframe.SkyValue;
import com.google.devtools.build.skyframe.Version;

/**
 * A wrapper around {@link SkyValueRetriever} to handle Bazel-on-Skyframe specific logic, metrics
 * gathering, and error handling.
 */
public final class SkyValueRetrieverUtils {

  public static RetrievalResult retrieveRemoteSkyValue(
      SkyKey key,
      Environment env,
      SkycacheReaderDepsProvider analysisCachingDeps,
      boolean requireTransitivePackages)
      throws InterruptedException {
    if (env.inErrorBubbling()) {
      // Remote retrieval during error bubbling causes incorrect error propagation. See b/449016469.
      return NoCachedData.of(MissReason.MISS_REASON_NOT_ATTEMPTED);
    }

    Label label =
        switch (key) {
          case ActionLookupKey alk -> alk.getLabel();
          case ActionLookupData ald -> ald.getLabel();
          case ActionLookupSummaryKey summaryKey -> summaryKey.argument().getLabel();
          case Artifact artifact -> artifact.getOwnerLabel();
          default -> throw new IllegalStateException("unexpected key: " + key.getCanonicalName());
        };

    if (label == null) {
      // If there's no label, there's no cached data.
      return NoCachedData.of(MissReason.MISS_REASON_NOT_ATTEMPTED);
    }

    SkyValueRetriever retriever = analysisCachingDeps.getSkyValueRetriever();
    RemoteAnalysisCacheClient client = analysisCachingDeps.getAnalysisCacheClient();
    if (retriever == null || client == null) {
      return NoCachedData.of(MissReason.MISS_REASON_NOT_ATTEMPTED);
    }

    RetrievalResult retrievalResult = null;
    // Keep retrieval state non-evictable so memory pressure doesn't drop in-flight lookups or miss
    // markers mid-evaluation (see b/594374246#comment3).
    RetrievalContext state = env.getNonEvictableState(RetrievalContext::new);
    if (state.isInitialQuery()) {
      state.setStartTimestampNanos(BlazeClock.nanoTime());
    }
    try {
      retrievalResult =
          retriever.tryRetrieve(env, new DefaultDependOnFutureShim(env), client, key, state);
      if (retrievalResult instanceof RetrievedValue(GenAqueryDirectoryInfo.BoundValue bound)) {
        // Analysis and execution entries can both contain report data from another output root.
        // Request the marker on hits as well, preserving the binding if this graph is reuploaded.
        var directories =
            (GenAqueryDirectoryInfo) env.getValue(GenAqueryDirectoryInfo.Key.INSTANCE);
        if (directories == null) {
          retrievalResult = Restart.RESTART;
        } else if (!directories.equals(bound.directories())) {
          var miss = NoCachedData.of(MissReason.MISS_REASON_INVALIDATED);
          state.rejectRetrievedValue(miss);
          retrievalResult = miss;
        } else {
          retrievalResult = new RetrievedValue(bound.value());
        }
      }
      retrievalResult =
          validateAndUnwrapAnalysisValue(
              key, retrievalResult, env, analysisCachingDeps, requireTransitivePackages, state);
      if ((key instanceof ConfiguredTargetKey || key instanceof AspectKey)
          && retrievalResult instanceof RetrievedValue(SkyValue value)) {
        // An incomplete analysis entry is a cache miss, never an installed value with an empty
        // query graph. Execution entries retain their existing format.
        if (!(value instanceof AnalysisCacheEntry entry) || entry.queryDependencies() == null) {
          throw new SerializationException("Analysis cache entry is missing query dependencies");
        }
        if (key instanceof ConfiguredTargetKey
            && entry.value() instanceof RemoteConfiguredTargetValue target) {
          retrievalResult =
              new RetrievedValue(target.withQueryDependencies(key, entry.queryDependencies()));
        } else if (key instanceof AspectKey && entry.value() instanceof AspectValue aspect) {
          retrievalResult =
              new RetrievedValue(aspect.withQueryDependencies(key, entry.queryDependencies()));
        } else {
          throw new SerializationException("Analysis cache entry has an incompatible value");
        }
      }
      if ((retrievalResult instanceof RetrievedValue || retrievalResult instanceof NoCachedData)
          && state.markResultRecorded()) {
        analysisCachingDeps.recordRetrievalResult(
            retrievalResult, key, state.getPhaseDurationMicros());
      }
    } catch (SerializationException e) {
      // Don't crash the build if deserialization failed. Gracefully fallback to local evaluation.
      if (state.markResultRecorded()) {
        analysisCachingDeps.recordSerializationException(e, key, state.getPhaseDurationMicros());
      }
      var miss = NoCachedData.of(e.getReason());
      // Validation can reject a decoded value after the retriever has memoized it. Do not retain
      // or repeatedly reject that payload on local-analysis restarts.
      if (state.getState() instanceof RetrievedValue) {
        state.rejectRetrievedValue(miss);
      }
      retrievalResult = miss;
    } finally {
      if (retrievalResult == Restart.RESTART) {
        state.addRestart();
      }
    }

    if (retrievalResult instanceof RetrievedValue(SkyValue v)
        && !(v instanceof DeserializedSkyValue)) {
      throw new IllegalStateException(
          "deserialized SkyValue of type "
              + v.getClass().getCanonicalName()
              + " does not implement DeserializedSkyValue. Try using"
              + " @AutoCodec(deserializedInterface = DeserializedSkyValue.class)");
    }

    return retrievalResult;
  }

  private static RetrievalResult validateAndUnwrapAnalysisValue(
      SkyKey key,
      RetrievalResult retrievalResult,
      Environment env,
      SkycacheReaderDepsProvider analysisCachingDeps,
      boolean requireTransitivePackages,
      RetrievalContext state) {
    if (!(key instanceof ActionLookupKey)
        || !(retrievalResult instanceof RetrievedValue(SkyValue value))) {
      return retrievalResult;
    }

    if (requireTransitivePackages) {
      var payload = value instanceof AnalysisValueWithMtsv versioned ? versioned.value() : value;
      if (payload instanceof AnalysisCacheEntry(ConfiguredObjectValue configured, _)
          && configured.getTransitivePackages() == null) {
        var miss = NoCachedData.of(MissReason.MISS_REASON_MISSING_TRANSITIVE_PACKAGES);
        state.rejectRetrievedValue(miss);
        return miss;
      }
    }

    if (value instanceof AnalysisValueWithMtsv(SkyValue innerValue, Version mtsv)) {
      if (analysisCachingDeps.getSkycacheAnalysisOnly()
          && env.getMaxTransitiveSourceVersionSoFar() != null) {
        env.injectVersion(mtsv);
      }
      return new RetrievedValue(innerValue);
    }
    if (analysisCachingDeps.getSkycacheAnalysisOnly()) {
      return NoCachedData.of(MissReason.MISS_REASON_MISSING_MTSV);
    }
    return retrievalResult;
  }

  public static void tryUploadAsync(
      SkycacheReaderDepsProvider cachingDeps, SkyKey key, SkyValue value, Environment env)
      throws InterruptedException {
    if (!cachingDeps.mode().isAsyncUpload()) {
      return;
    }

    SkycacheUploadClient uploadClient = cachingDeps.getSkycacheUploadClient();
    // TODO(b/527929697): Handle null uploadClient properly (e.g. fail the build cleanly).
    checkNotNull(uploadClient).tryUpload(key, value, env);
  }

  private SkyValueRetrieverUtils() {}
}
