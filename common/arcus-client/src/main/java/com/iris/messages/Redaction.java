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
package com.iris.messages;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.common.collect.Sets;

/**
 * Decides which parts of a message are secret, so that printing it for a log leaves them out.
 *
 * <p>This only changes what {@code toString} prints. Messages are serialized by GSON, which never
 * calls it, so nothing on the wire or in Cassandra changes.
 *
 * <p>A value is hidden when:
 * <ul>
 *   <li>its message type is one whose every attribute is secret (an S2 PIN or DSK, a new API key, a new session id);</li>
 *   <li>it is a notification parameter: they are free-form template input that carries reset tokens,
 *       verification tokens and invitation codes, so their values are hidden whatever they are called;</li>
 *   <li>or its name says it is secret ({@link #isSecretName(String)}), at any depth in nested maps and lists,
 *       unless the message type, or an attribute it is inside, is known to use that name for something
 *       else: a status code, the kind of a history entry or tracker event, or the list of a place's API keys.</li>
 * </ul>
 * A hidden value prints as {@value #REDACTED}. Nulls and booleans print as they are, since they can't
 * hold a secret and show whether one was sent.
 *
 * <p>A log line that has to say which session it is about prints {@link #fingerprint(String)} of the
 * session id instead of the id.
 */
public final class Redaction {

   public static final String REDACTED = "<redacted>";

   // Every attribute of these is secret: a Z-Wave S2 PIN or DSK, a new API key, or a new session id.
   // The platform and the hub both print messages through toString; see docs/zwave-s2-pin-pairing.md.
   private static final Set<String> SECRET_MESSAGE_TYPES = ImmutableSet.of(
         "hubzwave:S2PinRequired",
         "hubzwave:SubmitS2Pin",
         "subpairing:SubmitS2Pin",
         "subpairing:GetS2PinRequestResponse",
         "apikey:CreateResponse",
         "person:PasswordChanged"
   );

   // Notification requests: the keys of msgParams print, the values don't.
   private static final Set<String> NOTIFICATION_TYPES = ImmutableSet.of("note:Notify", "note:Email");
   private static final String MSG_PARAMS = "msgParams";

   // A name is secret when any of its words is one of these,
   private static final Set<String> SECRET_WORDS = ImmutableSet.of(
         "password", "passwd", "passphrase", "secret", "secrets", "credential", "credentials", "session"
   );
   // or when its last word is one of these,
   private static final Set<String> SECRET_LAST_WORDS = ImmutableSet.of(
         "token", "tokens", "code", "codes", "pin", "pins", "key", "keys", "answer", "answers"
   );
   // or when it is one of these lower-case names, which don't split into words.
   private static final Set<String> SECRET_NAMES = ImmutableSet.of(
         "apikey", "linkkey", "nwkkey", "networkkey", "installcode"
   );
   // These match a rule above but hold a lookup key, a status, part of an address or a count.
   private static final Set<String> NOT_SECRET_NAMES = ImmutableSet.of(
         "msgkey", "prefkey", "notificationkey", "nexttoken",
         "errorcode", "statecode", "zipcode", "productcode", "modelcode", "degradedcode", "accountingcode", "eascodes",
         "numpins", "numpinssupported", "placeswithpin"
   );
   private static final Set<String> CODE = ImmutableSet.of("code");
   private static final Set<String> KEY = ImmutableSet.of("key");
   // Names that aren't secret anywhere in these messages: a "code" that is a status or error code
   // rather than an invitation code; the "key" of a history entry, which names the kind of entry;
   // and the list of a place's API keys, whose entries hold each key's id, label, display prefix,
   // permissions and times, but never the key or its hash.
   private static final Map<String, Set<String>> NOT_SECRET_BY_TYPE = ImmutableMap.<String, Set<String>>builder()
         .put(ErrorEvent.MESSAGE_TYPE, ImmutableSet.of(ErrorEvent.CODE_ATTR))
         .put("hubadv:Attention", CODE)
         .put("subpairing:PairingFailed", CODE)
         .put("note:IvrNotificationRefused", CODE)
         .put("sess:Log", CODE)
         .put("nwssamecode:GetSameCodeResponse", CODE)
         .put("dev:ListHistoryEntriesResponse", KEY)
         .put("incident:ListHistoryEntriesResponse", KEY)
         .put("incident:HistoryAdded", KEY)
         .put("person:ListHistoryEntriesResponse", KEY)
         .put("place:ListHistoryEntriesResponse", KEY)
         .put("place:ListDashboardEntriesResponse", KEY)
         .put("rule:ListHistoryEntriesResponse", KEY)
         .put("subs:ListHistoryEntriesResponse", KEY)
         .put("subcare:ListDetailedActivityResponse", KEY)
         .put("apikey:ListKeysResponse", ImmutableSet.of("keys"))
         .build();
   // Names that aren't secret anywhere inside these attributes, in any message: an alarm incident's
   // tracker events have a "key" that names the kind of event. Incidents are sent in value changes,
   // attribute responses and incident lists, so this goes by the attribute rather than the message.
   private static final Map<String, Set<String>> NOT_SECRET_INSIDE = ImmutableMap.<String, Set<String>>of(
         "incident:tracker", KEY
   );

   // Messages nest a few levels at most; anything deeper is hidden rather than walked.
   private static final int MAX_DEPTH = 8;

   // 4 bytes of SHA-256: enough to tell the sessions in a log apart, far too few to recover the id
   private static final int FINGERPRINT_BYTES = 4;
   private static final Pattern UUID_DASHED =
         Pattern.compile("\\p{XDigit}{8}-\\p{XDigit}{4}-\\p{XDigit}{4}-\\p{XDigit}{4}-\\p{XDigit}{12}");
   private static final Pattern UUID_UNDASHED = Pattern.compile("\\p{XDigit}{32}");

   private Redaction() {
   }

   /**
    * True when an attribute or parameter called {@code name} holds a secret. A namespace prefix
    * ({@code mobiledevice:notificationToken}) is ignored, and the rest is split into camel-case words,
    * each compared without its trailing digits ({@code securityAnswer1} ends in answer):
    * <ul>
    *   <li>any word is password, passwd, passphrase, secret, credential or session;</li>
    *   <li>or the last word is token, code, pin, key or answer, or their plurals;</li>
    *   <li>or it is apikey, linkkey, nwkkey, networkkey or installcode;</li>
    *   <li>unless it is one of the names known to hold something else, such as msgKey, nextToken,
    *       errorCode, zipCode, numPins or placesWithPin.</li>
    * </ul>
    */
   public static boolean isSecretName(String name) {
      if(name == null || name.isEmpty()) {
         return false;
      }
      String local = name.substring(name.lastIndexOf(':') + 1);
      String lower = local.toLowerCase(Locale.ROOT);
      if(NOT_SECRET_NAMES.contains(lower)) {
         return false;
      }
      if(SECRET_NAMES.contains(lower)) {
         return true;
      }
      List<String> words = words(local);
      if(words.isEmpty()) {
         return false;
      }
      for(String word : words) {
         if(SECRET_WORDS.contains(withoutTrailingDigits(word))) {
            return true;
         }
      }
      return SECRET_LAST_WORDS.contains(withoutTrailingDigits(words.get(words.size() - 1)));
   }

   /**
    * A short label for a session id, so that log lines about one session can be matched without
    * printing the id: the first 8 hex digits of its SHA-256, or null for null. A UUID is hashed in its
    * stored form, lower case with dashes, since the session DAO also accepts it in upper case or without
    * dashes. It can't be turned back into the id, but only because a session id is random: don't use it
    * for a value that can be guessed, such as a password or a PIN.
    */
   public static String fingerprint(String sessionId) {
      if(sessionId == null) {
         return null;
      }
      byte[] digest;
      try {
         digest = MessageDigest.getInstance("SHA-256").digest(normalizeUuid(sessionId).getBytes(StandardCharsets.UTF_8));
      }
      catch(NoSuchAlgorithmException e) {
         // every JVM provides SHA-256
         return REDACTED;
      }
      StringBuilder sb = new StringBuilder(FINGERPRINT_BYTES * 2);
      for(int i = 0; i < FINGERPRINT_BYTES; i++) {
         sb.append(Character.forDigit((digest[i] >> 4) & 0xF, 16)).append(Character.forDigit(digest[i] & 0xF, 16));
      }
      return sb.toString();
   }

   /** A UUID, dashed or not and in either case, as lower case with dashes; anything else as it is. */
   static String normalizeUuid(String id) {
      if(!UUID_DASHED.matcher(id).matches() && !UUID_UNDASHED.matcher(id).matches()) {
         return id;
      }
      String hex = id.replace("-", "").toLowerCase(Locale.ROOT);
      return hex.substring(0, 8) + '-' + hex.substring(8, 12) + '-' + hex.substring(12, 16) + '-' + hex.substring(16, 20) + '-' + hex.substring(20);
   }

   /**
    * What {@code toString} should print for a message's attributes: {@link #REDACTED} for a secret
    * message type, otherwise the attributes with secret values replaced. Returns {@code attributes}
    * itself when nothing in it is secret.
    */
   public static Object attributesForLog(String messageType, Map<String, ?> attributes) {
      if(SECRET_MESSAGE_TYPES.contains(messageType)) {
         return REDACTED;
      }
      if(attributes == null || attributes.isEmpty()) {
         return attributes;
      }

      Set<String> notSecret = NOT_SECRET_BY_TYPE.getOrDefault(messageType, Collections.<String>emptySet());
      boolean notification = NOTIFICATION_TYPES.contains(messageType);
      // copied only once a value has to be hidden
      Map<Object, Object> printed = null;
      int index = 0;
      for(Map.Entry<String, ?> entry : attributes.entrySet()) {
         String name = entry.getKey();
         Object value = entry.getValue();
         Object print;
         if(notification && MSG_PARAMS.equals(name)) {
            print = maskValues(value);
         }
         else {
            print = forLog(name, value, notSecret, 0);
         }
         printed = put(printed, attributes, index++, name, print, value);
      }
      return printed != null ? printed : attributes;
   }

   /**
    * A copy of {@code params} for a record that is kept (the notification audit), with the values of
    * secret names ({@link #isSecretName(String)}) replaced by {@link #REDACTED}.
    */
   public static Map<String, String> maskSecretValues(Map<String, String> params) {
      if(params == null) {
         return null;
      }
      Map<String, String> masked = new LinkedHashMap<>();
      for(Map.Entry<String, String> entry : params.entrySet()) {
         String value = entry.getValue();
         masked.put(entry.getKey(), value != null && isSecretName(entry.getKey()) ? REDACTED : value);
      }
      return masked;
   }

   /**
    * {@code value} as it should print under {@code name}. {@code notSecret} holds the names that the
    * message type, or an attribute this one is inside, says aren't secret; what is nested below an
    * allowed name is still checked.
    */
   private static Object forLog(String name, Object value, Set<String> notSecret, int depth) {
      if(!notSecret.contains(name) && isSecretName(name)) {
         return mask(value);
      }
      Set<String> inside = NOT_SECRET_INSIDE.get(name);
      if(inside != null) {
         notSecret = notSecret.isEmpty() ? inside : Sets.union(notSecret, inside);
      }
      return nestedForLog(value, notSecret, depth + 1);
   }

   private static Object nestedForLog(Object value, Set<String> notSecret, int depth) {
      if(!(value instanceof Map) && !(value instanceof Collection)) {
         return value;
      }
      if(depth > MAX_DEPTH) {
         return REDACTED;
      }
      if(value instanceof Map) {
         Map<?, ?> map = (Map<?, ?>) value;
         Map<Object, Object> printed = null;
         int index = 0;
         for(Map.Entry<?, ?> entry : map.entrySet()) {
            Object print = forLog(String.valueOf(entry.getKey()), entry.getValue(), notSecret, depth);
            printed = put(printed, map, index++, entry.getKey(), print, entry.getValue());
         }
         return printed != null ? printed : value;
      }
      Collection<?> elements = (Collection<?>) value;
      List<Object> printed = null;
      int index = 0;
      for(Object element : elements) {
         Object print = nestedForLog(element, notSecret, depth + 1);
         if(printed == null && print != element) {
            printed = new ArrayList<>(elements.size());
            for(Object earlier : elements) {
               if(printed.size() == index) {
                  break;
               }
               printed.add(earlier);
            }
         }
         if(printed != null) {
            printed.add(print);
         }
         index++;
      }
      return printed != null ? printed : value;
   }

   /**
    * Adds the entry at {@code index} of {@code original} to {@code printed}, the copy being built of it.
    * Until a value has changed there is no copy, and nothing is added. The first changed value starts
    * the copy with the entries before it, so a map with nothing to hide is never copied.
    */
   private static Map<Object, Object> put(Map<Object, Object> printed, Map<?, ?> original, int index, Object key, Object print, Object value) {
      if(printed == null) {
         if(print == value) {
            return null;
         }
         printed = new LinkedHashMap<>();
         int copied = 0;
         for(Map.Entry<?, ?> earlier : original.entrySet()) {
            if(copied++ == index) {
               break;
            }
            printed.put(earlier.getKey(), earlier.getValue());
         }
      }
      printed.put(key, print);
      return printed;
   }

   private static Object maskValues(Object value) {
      if(!(value instanceof Map)) {
         return mask(value);
      }
      Map<Object, Object> masked = new LinkedHashMap<>();
      for(Map.Entry<?, ?> entry : ((Map<?, ?>) value).entrySet()) {
         masked.put(entry.getKey(), mask(entry.getValue()));
      }
      return masked;
   }

   private static Object mask(Object value) {
      if(value == null || value instanceof Boolean) {
         return value;
      }
      return REDACTED;
   }

   /**
    * Splits a camel-case name into lower-case words: lastPINUsage is last, pin, usage. A capital that
    * follows a run of capitals starts a new word when lower-case letters follow it, except a plural
    * "s" alone, so newPINs is new, pins.
    */
   static List<String> words(String name) {
      List<String> words = new ArrayList<>(4);
      StringBuilder word = new StringBuilder();
      int length = name.length();
      for(int i = 0; i < length; i++) {
         char c = name.charAt(i);
         if(!Character.isLetterOrDigit(c)) {
            flush(words, word);
            continue;
         }
         if(Character.isUpperCase(c) && word.length() > 0) {
            char previous = name.charAt(i - 1);
            boolean nextIsLower = i + 1 < length && Character.isLowerCase(name.charAt(i + 1));
            if(!Character.isUpperCase(previous) || (nextIsLower && !isPluralS(name, i + 1))) {
               flush(words, word);
            }
         }
         word.append(Character.toLowerCase(c));
      }
      flush(words, word);
      return words;
   }

   /** True when the lower-case run starting at {@code start} is just an "s". */
   private static boolean isPluralS(String name, int start) {
      return name.charAt(start) == 's' && (start + 1 == name.length() || !Character.isLowerCase(name.charAt(start + 1)));
   }

   private static String withoutTrailingDigits(String word) {
      int end = word.length();
      while(end > 0 && Character.isDigit(word.charAt(end - 1))) {
         end--;
      }
      return end == word.length() ? word : word.substring(0, end);
   }

   private static void flush(List<String> words, StringBuilder word) {
      if(word.length() > 0) {
         words.add(word.toString());
         word.setLength(0);
      }
   }
}
