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
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import org.eclipse.jdt.annotation.Nullable;
import org.slf4j.Logger;

import com.google.common.base.Ticker;
import com.google.common.cache.Cache;
import com.google.common.cache.CacheBuilder;

/**
 * For warnings about what a remote peer, such as a hub, sent. A peer can send the same thing at
 * message rate, so each warning is logged once per key (usually the peer's ID) per period, and at
 * debug in between. Where a peer chooses the keys too (an attribute name, say), a limit on warnings
 * per minute across all keys bounds what it can log by sending many. Values the peer controls go
 * through {@link #clean} first, so it can't forge log lines or fill them.
 */
public final class LogThrottle {
   // how much of a value a peer sent is logged
   public static final int MAX_VALUE_LENGTH = 100;
   // past this many keys the oldest are forgotten, which only lets their next warning through early
   private static final long MAX_KEYS = 10_000;
   private static final long MINUTE_NANOS = TimeUnit.MINUTES.toNanos(1);

   private final Cache<String, Boolean> warned;
   private final Ticker ticker;
   // 0 for no limit
   private final int maxPerMinute;
   private final AtomicLong minuteStart;
   private final AtomicInteger warnedThisMinute = new AtomicInteger();

   public LogThrottle(long period, TimeUnit unit) {
      this(period, unit, 0);
   }

   /**
    * @param maxPerMinute at most this many warnings a minute across all keys
    */
   public LogThrottle(long period, TimeUnit unit, int maxPerMinute) {
      this(period, unit, maxPerMinute, Ticker.systemTicker());
   }

   LogThrottle(long period, TimeUnit unit, int maxPerMinute, Ticker ticker) {
      this.warned = CacheBuilder.newBuilder()
            .expireAfterWrite(period, unit)
            .maximumSize(MAX_KEYS)
            .ticker(ticker)
            .build();
      this.ticker = ticker;
      this.maxPerMinute = maxPerMinute;
      this.minuteStart = new AtomicLong(ticker.read());
   }

   /**
    * True the first time for a key, and again once a period has passed since it last returned true
    * for that key, unless this minute's warnings are used up.
    */
   public boolean allow(String key) {
      if(warned.asMap().putIfAbsent(key, Boolean.TRUE) != null) {
         return false;
      }
      if(withinLimit()) {
         return true;
      }
      // not logged, so it doesn't count against the key: it is let through once the limit allows
      warned.asMap().remove(key, Boolean.TRUE);
      return false;
   }

   private boolean withinLimit() {
      if(maxPerMinute <= 0) {
         return true;
      }
      long now = ticker.read();
      long start = minuteStart.get();
      if(now - start >= MINUTE_NANOS && minuteStart.compareAndSet(start, now)) {
         warnedThisMinute.set(0);
      }
      return warnedThisMinute.incrementAndGet() <= maxPerMinute;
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
    * Logs at info if {@link #allow} lets the key through, and at debug otherwise.
    */
   public void info(Logger logger, String key, String format, Object... args) {
      if(allow(key)) {
         logger.info(format, args);
      }
      else if(logger.isDebugEnabled()) {
         logger.debug(format, args);
      }
   }

   /**
    * A value a peer sent, safe to log: at most {@link #MAX_VALUE_LENGTH} UTF-16 units, without
    * splitting a character, and with line breaks, other control characters, format characters (bidi
    * overrides and isolates, zero-width and tag characters) and unpaired surrogates replaced by '?', so
    * it can't start a log line of its own or change how one reads.
    */
   public static String clean(@Nullable Object value) {
      if(value == null) {
         return "null";
      }
      String text = value.toString();
      StringBuilder cleaned = new StringBuilder(Math.min(text.length(), MAX_VALUE_LENGTH) + 3);
      int i = 0;
      while(i < text.length()) {
         int codePoint = text.codePointAt(i);
         int units = Character.charCount(codePoint);
         if(i + units > MAX_VALUE_LENGTH) {
            break;
         }
         int type = Character.getType(codePoint);
         boolean unsafe =
               Character.isISOControl(codePoint) ||
               type == Character.LINE_SEPARATOR ||
               type == Character.PARAGRAPH_SEPARATOR ||
               type == Character.FORMAT ||
               type == Character.SURROGATE;
         if(unsafe) {
            cleaned.append('?');
         }
         else {
            cleaned.appendCodePoint(codePoint);
         }
         i += units;
      }
      if(i < text.length()) {
         cleaned.append("...");
      }
      return cleaned.toString();
   }
}
