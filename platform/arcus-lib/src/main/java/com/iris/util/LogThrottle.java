/*
 * Copyright 2019 Arcus Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *   http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.iris.util;

import java.util.concurrent.TimeUnit;

import org.eclipse.jdt.annotation.Nullable;
import org.slf4j.Logger;

import com.google.common.base.Ticker;
import com.google.common.cache.Cache;
import com.google.common.cache.CacheBuilder;

/**
 * For warnings about what a remote peer, such as a hub, sent. A peer can send the same thing at
 * message rate, so each warning is logged once per key (usually the peer's ID) per period, and at
 * debug in between. Values the peer controls go through {@link #clean} first, so it can't forge log
 * lines or fill them.
 */
public final class LogThrottle {
   // how much of a value a peer sent is logged
   public static final int MAX_VALUE_LENGTH = 100;
   // past this many keys the oldest are forgotten, which only lets their next warning through early
   private static final long MAX_KEYS = 10_000;

   private final Cache<String, Boolean> warned;

   public LogThrottle(long period, TimeUnit unit) {
      this(period, unit, Ticker.systemTicker());
   }

   LogThrottle(long period, TimeUnit unit, Ticker ticker) {
      this.warned = CacheBuilder.newBuilder()
            .expireAfterWrite(period, unit)
            .maximumSize(MAX_KEYS)
            .ticker(ticker)
            .build();
   }

   /**
    * True the first time for a key, and again once a period has passed since it last returned true
    * for that key.
    */
   public boolean allow(String key) {
      return warned.asMap().putIfAbsent(key, Boolean.TRUE) == null;
   }

   /**
    * Logs at warn if {@link #allow} lets the key through, and at debug otherwise.
    */
   public void warn(Logger logger, String key, String format, Object... args) {
      if(allow(key)) {
         logger.warn(format, args);
      }
      else if(logger.isDebugEnabled()) {
         logger.debug(format, args);
      }
   }

   /**
    * A value a peer sent, safe to log: at most {@link #MAX_VALUE_LENGTH} characters, with line breaks,
    * other control characters and format characters (bidi overrides and isolates, zero-width
    * characters) replaced by '?', so it can't start a log line of its own or reorder how one reads.
    */
   public static String clean(@Nullable Object value) {
      if(value == null) {
         return "null";
      }
      String text = value.toString();
      boolean truncated = text.length() > MAX_VALUE_LENGTH;
      int length = truncated ? MAX_VALUE_LENGTH : text.length();
      if(truncated && Character.isHighSurrogate(text.charAt(length - 1))) {
         // don't cut a character in two
         length--;
      }
      StringBuilder cleaned = new StringBuilder(length + 3);
      for(int i = 0; i < length; i++) {
         char c = text.charAt(i);
         int type = Character.getType(c);
         boolean unsafe =
               Character.isISOControl(c) ||
               type == Character.LINE_SEPARATOR ||
               type == Character.PARAGRAPH_SEPARATOR ||
               type == Character.FORMAT;
         cleaned.append(unsafe ? '?' : c);
      }
      if(truncated) {
         cleaned.append("...");
      }
      return cleaned.toString();
   }
}
