// Copyright 2014 The Bazel Authors. All rights reserved.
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
package com.google.devtools.build.skyframe;

import java.lang.ref.WeakReference;
import java.util.AbstractList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Objects;
import java.util.RandomAccess;
import java.util.concurrent.atomic.AtomicIntegerArray;
import java.util.concurrent.atomic.AtomicReferenceArray;

/**
 * Stores a long list of dependencies. Lists often differ only in their prefixes or suffixes.
 * Sharing fixed-size arrays lets us reuse their common runs without changing discovery order.
 *
 * <p>Only full pages are shared. A node can append reverse dependencies to its private last page
 * under the node lock. Once full, that page is immutable.
 */
final class SharedDepPages<E> extends AbstractList<E> implements RandomAccess {
  private static final int PAGE_SHIFT = 6;
  private static final int PAGE_SIZE = 1 << PAGE_SHIFT;
  private static final int PAGE_MASK = PAGE_SIZE - 1;
  static final int MIN_ELEMENTS = 2 * PAGE_SIZE;

  // The cache owns neither keys nor pages. Collisions and races only cost sharing.
  private static final AtomicReferenceArray<WeakReference<Object[]>> RECENT_PAGES =
      new AtomicReferenceArray<>(1 << 16);

  private static final AtomicIntegerArray RECENT_SAMPLES = new AtomicIntegerArray(1 << 16);

  /**
   * Use flat storage if most pages look unique. Fingerprint collisions can cost memory, but sharing
   * still requires identical references throughout a page.
   */
  static boolean worthPaging(Collection<?> deps) {
    if (deps.size() < MIN_ELEMENTS) {
      return false;
    }
    int pageCount = deps.size() / PAGE_SIZE;
    int needed = Math.ceilDiv(pageCount, 2);
    var it = deps.iterator();
    for (int p = 0; p < pageCount; p++) {
      int hash = 1;
      for (int i = 0; i < PAGE_SIZE; i++) {
        hash = 31 * hash + System.identityHashCode(it.next());
      }
      int slot = (hash ^ (hash >>> 16)) & (RECENT_SAMPLES.length() - 1);
      if (RECENT_SAMPLES.getAndSet(slot, hash) == hash && --needed == 0) {
        return true;
      }
    }
    return false;
  }

  private Object[][] pages;
  private int size;

  SharedDepPages(Collection<? extends E> input) {
    size = input.size();
    if (size < MIN_ELEMENTS) {
      throw new IllegalArgumentException("Expected at least two pages, got " + size + " elements");
    }
    pages = new Object[Math.ceilDiv(size, PAGE_SIZE)][];
    var it = input.iterator();
    Object[] buffer = null;
    for (int p = 0; p < pages.length; p++) {
      int n = Math.min(PAGE_SIZE, size - (p << PAGE_SHIFT));
      if (buffer == null || n != PAGE_SIZE) {
        buffer = new Object[n];
      }
      for (int i = 0; i < n; i++) {
        buffer[i] = it.next();
      }
      pages[p] = n == PAGE_SIZE ? intern(buffer) : buffer;
      // Reuse the buffer if the cache already had an identical page.
      if (pages[p] == buffer) {
        buffer = null;
      }
    }
  }

  /** Only the reverse dependencies of the locked node that owns this list may be extended. */
  @Override
  public boolean add(E key) {
    int p = size >>> PAGE_SHIFT;
    int slot = size & PAGE_MASK;
    if (p == pages.length) {
      pages = Arrays.copyOf(pages, p + (p >>> 1));
    }
    if (slot == 0) {
      pages[p] = new Object[PAGE_SIZE];
    } else if (slot == pages[p].length) {
      pages[p] = Arrays.copyOf(pages[p], PAGE_SIZE);
    }
    pages[p][slot] = key;
    if (slot == PAGE_MASK) {
      pages[p] = intern(pages[p]);
    }
    size++;
    modCount++;
    return true;
  }

  private static Object[] intern(Object[] page) {
    int h = System.identityHashCode(page[0]);
    h = 31 * h + System.identityHashCode(page[PAGE_SIZE / 2]);
    h = 31 * h + System.identityHashCode(page[PAGE_MASK]);
    int slot = (h ^ (h >>> 16)) & (RECENT_PAGES.length() - 1);
    var ref = RECENT_PAGES.getAcquire(slot);
    Object[] hit = ref == null ? null : ref.get();
    if (hit != null && identical(hit, page)) {
      return hit;
    }
    RECENT_PAGES.setRelease(slot, new WeakReference<>(page));
    return page;
  }

  private static boolean identical(Object[] a, Object[] b) {
    for (int i = 0; i < PAGE_SIZE; i++) {
      if (a[i] != b[i]) {
        return false;
      }
    }
    return true;
  }

  @Override
  public int size() {
    return size;
  }

  @Override
  @SuppressWarnings("unchecked") // Shared pages contain identical references in the same order.
  public E get(int i) {
    Objects.checkIndex(i, size);
    return (E) pages[i >>> PAGE_SHIFT][i & PAGE_MASK];
  }

  @Override
  public Object[] toArray() {
    var result = new Object[size];
    int i = 0;
    while (i < size) {
      int count = Math.min(size - i, PAGE_SIZE);
      System.arraycopy(pages[i >>> PAGE_SHIFT], 0, result, i, count);
      i += count;
    }
    return result;
  }
}
