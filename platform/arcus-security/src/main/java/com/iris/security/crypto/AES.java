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
package com.iris.security.crypto;

import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import javax.crypto.spec.GCMParameterSpec;

import com.google.common.primitives.Bytes;
import org.apache.commons.lang3.StringUtils;
import org.apache.shiro.crypto.hash.Sha256Hash;

import com.google.common.base.Preconditions;
import com.google.inject.Inject;
import com.google.inject.name.Named;
import com.iris.Utils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchProviderException;
import java.security.SecureRandom;
import java.util.Arrays;

/**
 * This class requires the Unlimited Strength Jurisdiction Policy installed.  See:
 * http://www.oracle.com/technetwork/java/javase/downloads/jce8-download-2133166.html
 */
public class AES {
   private static final Logger logger = LoggerFactory.getLogger(AES.class);

   private static final String KEY_ALG = "AES";
   private static final String CIPHER_ALG = "AES/CBC/PKCS5Padding";
   private static final int GCM_IV_LENGTH = 12;

   @Inject
   @Named("iris.aes.secret")
   private String secret;

   @Inject
   @Named("iris.aes.iv")
   private String unsafeIV;

   /**
    * Whether a value that isn't valid AES-GCM is tried as the old AES-CBC format. Nothing has
    * written that format since the 2019.9.0 migration re-encrypted every person, so it is off
    * unless a deployment that still holds such values turns it on.
    */
   @Inject(optional = true)
   @Named("iris.aes.cbc.fallback")
   private boolean cbcFallback = false;

   private final SecureRandom random = new SecureRandom();

   public AES() {
   }

   public AES(String secret, String unsafeIV) {
      this.secret = secret;
      this.unsafeIV = unsafeIV;
   }

   public AES(String secret, String unsafeIV, boolean cbcFallback) {
      this(secret, unsafeIV);
      this.cbcFallback = cbcFallback;
   }

   /**
    * @param key
    * @param value
    * @return Encrypted value base64 encoded
    */
   public String encrypt(String key, String value) {
      return encryptSafe(key, value);
   }

   /**
    * This is the old version of the Arcus crypto implementation.
    * AES CBC is subject to padding vulnerabilities and fallen into decline.
    *
    * TODO: this should be deleted, as we shouldn't encrypt this way anymore.
    *
    * @param key
    * @param value
    * @return
    */
   protected String encryptUnsafe(String key, String value) {
      Preconditions.checkNotNull(key, "key cannot be null");
      if (StringUtils.isBlank(value)) {
         return null;
      }

      try {
         SecretKey secretKey = new SecretKeySpec(sha1(key, secret), KEY_ALG);
         IvParameterSpec ivParamSpec = new IvParameterSpec(md5(unsafeIV));

         Cipher cipher = Cipher.getInstance(CIPHER_ALG);
         cipher.init(Cipher.ENCRYPT_MODE, secretKey, ivParamSpec);

         byte[] encrypted = cipher.doFinal(value.getBytes("UTF-8"));
         return Utils.b64Encode(encrypted);
      } catch (Exception e) {
         throw new RuntimeException(e);
      }
   }

   /**
    * "Safe" encryptor that uses AES-GCM
    *
    * @param key
    * @param value
    * @return
    */
   protected String encryptSafe(String key, String value) {
      Preconditions.checkNotNull(key, "key cannot be null");
      if (StringUtils.isBlank(value)) {
         return null;
      }

      try {
         SecretKeySpec keySpec = new SecretKeySpec(sha1(key, secret), KEY_ALG);
         byte[] iv = new byte[GCM_IV_LENGTH];
         this.random.nextBytes(iv);

         Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding", "BC");
         IvParameterSpec ivParamSpec = new IvParameterSpec(iv);

         cipher.init(Cipher.ENCRYPT_MODE, keySpec, ivParamSpec);

         byte data[] = cipher.doFinal(value.getBytes("UTF-8"));

         // Store the iv before the ciphertext
         byte[] ciphertext = Bytes.concat(iv, data);
         return Utils.b64Encode(ciphertext);
      } catch (NoSuchProviderException e) {
         logger.error("Couldn't find BouncyCastle Provider!", e);
         throw new RuntimeException(e);
      } catch (Exception e) {
         throw new RuntimeException(e);
      }
   }

   /**
    * @param key
    * @param value base 64 encoded
    * @return
    */
   public String decrypt(String key, String value) {
      return decrypt(key, value, cbcFallback);
   }

   /**
    * Decrypts a value that may still be in the old AES-CBC format, whatever the setting says.
    * Only for moving such values to AES-GCM.
    */
   public String decryptForMigration(String key, String value) {
      return decrypt(key, value, true);
   }

   private String decrypt(String key, String value, boolean allowCbc) {
      try {
         return decryptSafe(key, value);
      } catch (RuntimeException e) {
         if (!allowCbc) {
            throw e;
         }
      }
      String decrypted = decryptUnsafe(key, value);
      logger.warn("Decrypted a value stored in the old AES-CBC format; run the modelmanager crypto migration to re-encrypt it");
      return decrypted;
   }

   /**
    * Unsafe AES-CBC encryption
    *
    * @param key
    * @param value
    * @return
    */
   protected String decryptUnsafe(String key, String value) {
      Preconditions.checkNotNull(key, "key cannot be null");
      if (StringUtils.isBlank(value)) {
         return null;
      }

      try {
         SecretKey secretKey = new SecretKeySpec(sha1(key, secret), KEY_ALG);
         IvParameterSpec ivParamSpec = new IvParameterSpec(md5(unsafeIV));
         Cipher cipher = Cipher.getInstance(CIPHER_ALG);
         cipher.init(Cipher.DECRYPT_MODE, secretKey, ivParamSpec);
         byte[] encrypted = cipher.doFinal(Utils.b64Decode(value));
         return new String(encrypted, "UTF-8");
      } catch (Exception e) {
         throw new RuntimeException(e);
      }
   }

   /**
    * Decrypt data encrypted with encryptSafe()
    *
    * @param key
    * @param value
    * @return
    */
   protected String decryptSafe(String key, String value) {
      Preconditions.checkNotNull(key, "key cannot be null");
      if (StringUtils.isBlank(value)) {
         return null;
      }

      try {
         byte[] decoded = Utils.b64Decode(value);

         SecretKey secretKey = new SecretKeySpec(sha1(key, secret), KEY_ALG);
         IvParameterSpec ivParamSpec = new IvParameterSpec(Arrays.copyOfRange(decoded, 0, GCM_IV_LENGTH));

         Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding", "BC");
         cipher.init(Cipher.DECRYPT_MODE, secretKey, ivParamSpec);

         byte[] plaintext = cipher.doFinal(Arrays.copyOfRange(decoded, GCM_IV_LENGTH, decoded.length));
         return new String(plaintext, "UTF-8");
      } catch (NoSuchProviderException e) {
         logger.error("Couldn't find BouncyCastle Provider!", e);
         throw new RuntimeException(e);
      } catch (Exception e) {
         throw new RuntimeException(e);
      }
   }

   // XXX: why is this called sha1?
   // Package-private so AESKnownAnswerTest can pin the exact bytes: these two
   // helpers derive the AES key and the AES-CBC IV for data already encrypted
   // at rest, so their output must never change.
   static byte[] sha1(String key, String salt) throws Exception {
      return new Sha256Hash(key, salt).getBytes();
   }

   /**
    * Replacement for Shiro's {@code Md5Hash}, which Shiro 2.x removed.
    *
    * <p>
    * {@code new Md5Hash(str).getBytes()} was a single, unsalted MD5 pass over
    * the UTF-8 bytes of {@code str} -- Shiro's {@code CodecSupport} always
    * decoded Strings as UTF-8 -- so this is byte-for-byte the same digest.
    * {@code AESKnownAnswerTest} pins it against values captured from the
    * 1.13.0 build; it must stay identical because the result is the AES-CBC IV
    * for data that is already encrypted at rest.
    * </p>
    */
   static byte[] md5(String str) throws Exception {
      return MessageDigest.getInstance("MD5").digest(str.getBytes(StandardCharsets.UTF_8));
   }
}