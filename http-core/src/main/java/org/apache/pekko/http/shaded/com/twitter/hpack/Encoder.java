/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * license agreements; and to You under the Apache License, version 2.0:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * This file is part of the Apache Pekko project, which was derived from Akka.
 */

/*
 * Copyright (C) 2009-2022 Lightbend Inc. <https://www.lightbend.com>
 */

/*
 * Adapted from github.com/twitter/hpack with this license:
 *
 * Copyright 2014 Twitter, Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.apache.pekko.http.shaded.com.twitter.hpack;

import java.util.Arrays;
import org.apache.pekko.http.impl.util.ByteStringOutputStream;
import org.apache.pekko.http.impl.util.StringTools;
import org.apache.pekko.http.javadsl.settings.HpackIndexingPolicy;
import org.apache.pekko.http.shaded.com.twitter.hpack.HpackUtil.IndexType;

public final class Encoder {

  private static final int BUCKET_SIZE = 17;
  private static final int EXACT_BUCKET_SIZE = 64;
  private static final String EMPTY = "";

  // for testing
  private final boolean useIndexing;
  private final boolean forceHuffmanOn;
  private final boolean forceHuffmanOff;

  // a linked hash map of header fields
  private final HeaderEntry[] headerFields = new HeaderEntry[BUCKET_SIZE];
  // Exact lookups use a separate chain; name-only lookup still needs the newest matching name.
  private final HeaderEntry[] exactFields = new HeaderEntry[EXACT_BUCKET_SIZE];
  private final HeaderEntry head = new HeaderEntry(-1, EMPTY, EMPTY, Integer.MAX_VALUE, null);
  private int size;
  private int capacity;

  /** Creates a new encoder. */
  public Encoder(int maxHeaderTableSize) {
    this(maxHeaderTableSize, true, false, false);
  }

  /** Constructor for testing only. */
  Encoder(
      int maxHeaderTableSize,
      boolean useIndexing,
      boolean forceHuffmanOn,
      boolean forceHuffmanOff) {
    if (maxHeaderTableSize < 0) {
      throw new IllegalArgumentException("Illegal Capacity: " + maxHeaderTableSize);
    }
    this.useIndexing = useIndexing;
    this.forceHuffmanOn = forceHuffmanOn;
    this.forceHuffmanOff = forceHuffmanOff;
    this.capacity = maxHeaderTableSize;
    head.before = head.after = head;
  }

  /** Encode the header field into the header block. */
  public void encodeHeader(
      ByteStringOutputStream out, String name, String value, boolean sensitive) {
    encodeHeader(out, name, value, sensitive, null);
  }

  /** Apply the supplied policy only if the field would be inserted. */
  public void encodeHeader(
      ByteStringOutputStream out,
      String name,
      String value,
      boolean sensitive,
      HpackIndexingPolicy policy) {
    // If the header value is sensitive then it must never be indexed
    if (sensitive) {
      int nameIndex = getNameIndex(name);
      encodeLiteral(out, name, value, IndexType.NEVER, nameIndex);
      return;
    }

    // If the peer will only use the static table
    if (capacity == 0) {
      int staticTableIndex = StaticTable.getIndex(name, value);
      if (staticTableIndex == -1) {
        int nameIndex = StaticTable.getIndex(name);
        encodeLiteral(out, name, value, IndexType.NONE, nameIndex);
      } else {
        encodeInteger(out, 0x80, 7, staticTableIndex);
      }
      return;
    }

    HeaderEntry headerField = getEntry(name, value);
    if (headerField != null) {
      int index = getIndex(headerField) + StaticTable.length;
      // Section 6.1. Indexed Header Field Representation
      encodeInteger(out, 0x80, 7, index);
    } else {
      int headerSize = HeaderField.sizeOf(name, value);

      // If the headerSize is greater than the max table size then it must be encoded literally
      if (headerSize > capacity) {
        int nameIndex = getNameIndex(name);
        encodeLiteral(out, name, value, IndexType.NONE, nameIndex);
      } else {
        int staticTableIndex = StaticTable.getIndex(name, value);
        if (staticTableIndex != -1) {
          // Section 6.1. Indexed Header Field Representation
          encodeInteger(out, 0x80, 7, staticTableIndex);
        } else {
          int nameIndex = getNameIndex(name);
          // The dynamic table keeps the Strings and counts their chars, while the peer records the
          // octets it received and counts those (RFC 7541 section 4.1). They only agree if every
          // char is written as its own octet: a char above 0xFF is written as '?', and a surrogate
          // pair as a single '?'. Such a field is not indexed, so that both tables keep the same
          // entries and size.
          if (useIndexing
              && isLatin1(name)
              && isLatin1(value)
              && (policy == null || !policy.skipInsertion(name, value))) {
            ensureCapacity(headerSize);
            encodeLiteral(out, name, value, IndexType.INCREMENTAL, nameIndex);
            add(name, value);
          } else {
            encodeLiteral(out, name, value, IndexType.NONE, nameIndex);
          }
        }
      }
    }
  }

  /** Whether every char of the string is written as the octet of the same value. */
  private static boolean isLatin1(String string) {
    for (int i = 0; i < string.length(); i++) {
      if (string.charAt(i) > 0xFF) {
        return false;
      }
    }
    return true;
  }

  /** Set the maximum table size. */
  public void setMaxHeaderTableSize(ByteStringOutputStream out, int maxHeaderTableSize) {
    if (maxHeaderTableSize < 0) {
      throw new IllegalArgumentException("Illegal Capacity: " + maxHeaderTableSize);
    }
    if (capacity == maxHeaderTableSize) {
      return;
    }
    capacity = maxHeaderTableSize;
    ensureCapacity(0);
    encodeInteger(out, 0x20, 5, maxHeaderTableSize);
  }

  /** Return the maximum table size. */
  public int getMaxHeaderTableSize() {
    return capacity;
  }

  /** Encode integer according to Section 5.1. */
  private static void encodeInteger(ByteStringOutputStream out, int mask, int n, int i) {
    if (n < 0 || n > 8) {
      throw new IllegalArgumentException("N: " + n);
    }
    int nbits = 0xFF >>> (8 - n);
    if (i < nbits) {
      out.write(mask | i);
    } else {
      out.write(mask | nbits);
      int length = i - nbits;
      while (true) {
        if ((length & ~0x7F) == 0) {
          out.write(length);
          return;
        } else {
          out.write((length & 0x7F) | 0x80);
          length >>>= 7;
        }
      }
    }
  }

  /** Encode string literal according to Section 5.2. */
  private void encodeStringLiteral(ByteStringOutputStream out, String string) {
    // convert once up front: the length computation, the Huffman coder and the raw literal all work
    // on the octets
    byte[] stringBytes = StringTools.asciiStringBytes(string);
    int length = stringBytes.length;
    int huffmanLength = Huffman.ENCODER.getEncodedLength(stringBytes);
    if ((huffmanLength < length && !forceHuffmanOff) || forceHuffmanOn) {
      encodeInteger(out, 0x80, 7, huffmanLength);
      int position = out.reserve(huffmanLength);
      Huffman.ENCODER.encode(stringBytes, out.array(), position, huffmanLength);
    } else {
      encodeInteger(out, 0x00, 7, length);
      out.write(stringBytes, 0, length);
    }
  }

  /** Encode literal header field according to Section 6.2. */
  private void encodeLiteral(
      ByteStringOutputStream out, String name, String value, IndexType indexType, int nameIndex) {
    int mask;
    int prefixBits;
    switch (indexType) {
      case INCREMENTAL:
        mask = 0x40;
        prefixBits = 6;
        break;
      case NONE:
        mask = 0x00;
        prefixBits = 4;
        break;
      case NEVER:
        mask = 0x10;
        prefixBits = 4;
        break;
      default:
        throw new IllegalStateException("should not reach here");
    }
    encodeInteger(out, mask, prefixBits, nameIndex == -1 ? 0 : nameIndex);
    if (nameIndex == -1) {
      encodeStringLiteral(out, name);
    }
    encodeStringLiteral(out, value);
  }

  private int getNameIndex(String name) {
    int index = StaticTable.getIndex(name);
    if (index == -1) {
      index = getIndex(name);
      if (index >= 0) {
        index += StaticTable.length;
      }
    }
    return index;
  }

  /**
   * Ensure that the dynamic table has enough room to hold 'headerSize' more bytes. Removes the
   * oldest entry from the dynamic table until sufficient space is available.
   */
  private void ensureCapacity(int headerSize) {
    while (size + headerSize > capacity) {
      int index = length();
      if (index == 0) {
        break;
      }
      remove();
    }
  }

  /** Return the number of header fields in the dynamic table. Exposed for testing. */
  int length() {
    return size == 0 ? 0 : head.after.index - head.before.index + 1;
  }

  /** Return the size of the dynamic table. Exposed for testing. */
  int size() {
    return size;
  }

  /** Return the header field at the given index. Exposed for testing. */
  HeaderField getHeaderField(int index) {
    HeaderEntry entry = head;
    while (index-- >= 0) {
      entry = entry.before;
    }
    return entry;
  }

  /**
   * Returns the header entry with the lowest index value for the header field. Returns null if
   * header field is not in the dynamic table.
   */
  private HeaderEntry getEntry(String name, String value) {
    if (length() == 0 || name == null || value == null) {
      return null;
    }
    // An empty name bucket rules out an exact hit; the newest match needs no second lookup.
    int nameHash = hash(name);
    HeaderEntry newest = headerFields[index(nameHash)];
    if (newest == null) {
      return null;
    }
    if (newest.hash == nameHash && name.equals(newest.name) && value.equals(newest.value)) {
      return newest;
    }
    int h = pairHash(name, value);
    for (HeaderEntry e = exactFields[exactIndex(h)]; e != null; e = e.nextExact) {
      if (e.exactHash == h && name.equals(e.name) && value.equals(e.value)) {
        return e;
      }
    }
    return null;
  }

  /**
   * Returns the lowest index value for the header field name in the dynamic table. Returns -1 if
   * the header field name is not in the dynamic table.
   */
  private int getIndex(String name) {
    if (length() == 0 || name == null) {
      return -1;
    }
    int h = hash(name);
    int i = index(h);
    for (HeaderEntry e = headerFields[i]; e != null; e = e.next) {
      if (e.hash == h && name.equals(e.name)) {
        return getIndex(e);
      }
    }
    return -1;
  }

  /** Compute the 1-based dynamic-table index without colliding with a wrapped -1 entry counter. */
  private int getIndex(HeaderEntry entry) {
    return entry.index - head.before.index + 1;
  }

  /**
   * Add the header field to the dynamic table. Entries are evicted from the dynamic table until the
   * size of the table and the new header field is less than the table's capacity. If the size of
   * the new entry is larger than the table's capacity, the dynamic table will be cleared.
   */
  private void add(String name, String value) {
    int headerSize = HeaderField.sizeOf(name, value);

    // Clear the table if the header field size is larger than the capacity.
    if (headerSize > capacity) {
      clear();
      return;
    }

    // Evict oldest entries until we have enough capacity.
    while (size + headerSize > capacity) {
      remove();
    }

    int h = hash(name);
    int i = index(h);
    HeaderEntry old = headerFields[i];
    HeaderEntry e = new HeaderEntry(h, name, value, head.before.index - 1, old);
    headerFields[i] = e;
    e.exactHash = pairHash(name, value);
    int key = exactIndex(e.exactHash);
    e.nextExact = exactFields[key];
    exactFields[key] = e;
    e.addBefore(head);
    size += headerSize;
  }

  /** Remove and return the oldest header field from the dynamic table. */
  private HeaderField remove() {
    if (size == 0) {
      return null;
    }
    HeaderEntry eldest = head.after;
    int h = eldest.hash;
    int i = index(h);
    HeaderEntry prev = headerFields[i];
    HeaderEntry e = prev;
    while (e != null) {
      HeaderEntry next = e.next;
      if (e == eldest) {
        if (prev == eldest) {
          headerFields[i] = next;
        } else {
          prev.next = next;
        }
        unlinkExact(eldest);
        eldest.remove();
        size -= eldest.size();
        return eldest;
      }
      prev = e;
      e = next;
    }
    return null;
  }

  private static int pairHash(String name, String value) {
    // A bounded fingerprint chooses the bucket; getEntry compares both fields before returning.
    // Values of one name often share a long prefix, so it reads mostly the last chars.
    int length = value.length();
    int h = 31 * name.hashCode() + length;
    if (length != 0) {
      h = 31 * h + value.charAt(length >>> 1);
      for (int i = Math.max(0, length - 4); i < length; i++) {
        h = 31 * h + value.charAt(i);
      }
    }
    return h ^ (h >>> 16);
  }

  private static int exactIndex(int hash) {
    return hash & (EXACT_BUCKET_SIZE - 1);
  }

  private void unlinkExact(HeaderEntry entry) {
    int bucket = exactIndex(entry.exactHash);
    HeaderEntry current = exactFields[bucket];
    if (current == entry) {
      exactFields[bucket] = entry.nextExact;
    } else {
      while (current.nextExact != entry) {
        current = current.nextExact;
      }
      current.nextExact = entry.nextExact;
    }
    entry.nextExact = null;
  }

  /** Remove all entries from the dynamic table. */
  private void clear() {
    Arrays.fill(headerFields, null);
    Arrays.fill(exactFields, null);
    head.before = head.after = head;
    this.size = 0;
  }

  /** Returns the hash code for the given header field name. */
  private static int hash(String name) {
    int h = name.hashCode();
    if (h > 0) {
      return h;
    } else if (h == Integer.MIN_VALUE) {
      return Integer.MAX_VALUE;
    } else {
      return -h;
    }
  }

  /** Returns the index into the hash table for the hash code h. */
  private static int index(int h) {
    return h % BUCKET_SIZE;
  }

  /** A linked hash map HeaderField entry. */
  private static class HeaderEntry extends HeaderField {
    // These fields comprise the doubly linked list used for iteration.
    HeaderEntry before, after;

    // next follows the name bucket; nextExact follows the name/value fingerprint bucket.
    HeaderEntry next, nextExact;
    int hash;

    // The fingerprint of name and value: checked before the strings, and finds the bucket again.
    int exactHash;

    // This is used to compute the index in the dynamic table.
    int index;

    /** Creates new entry. */
    HeaderEntry(int hash, String name, String value, int index, HeaderEntry next) {
      super(name, value);
      this.index = index;
      this.hash = hash;
      this.next = next;
    }

    /** Removes this entry from the linked list. */
    private void remove() {
      before.after = after;
      after.before = before;
      before = null; // null reference to prevent nepotism with generational GC.
      after = null; // null reference to prevent nepotism with generational GC.
      next = null; // null reference to prevent nepotism with generational GC.
    }

    /** Inserts this entry before the specified existing entry in the list. */
    private void addBefore(HeaderEntry existingEntry) {
      after = existingEntry;
      before = existingEntry.before;
      before.after = this;
      after.before = this;
    }
  }
}
