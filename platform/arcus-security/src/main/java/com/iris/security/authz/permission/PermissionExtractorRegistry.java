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
package com.iris.security.authz.permission;

import java.util.HashMap;
import java.util.Map;

import com.google.inject.Inject;
import com.google.inject.Singleton;
import com.iris.messages.PlatformMessage;
import com.iris.security.authz.AuthzUtil;

@Singleton
public class PermissionExtractorRegistry {

   private final Map<String,PermissionExtractor> extractors = new HashMap<>();
   private final PermissionExtractor fallbackExtractor = new DefaultPermissionExtractor();

   @Inject
   public PermissionExtractorRegistry(Map<String,PermissionExtractor> extractors) {
      this.extractors.putAll(extractors);
   }

   public PermissionExtractor getPermissionExtractor(PlatformMessage message) {
      // by the named type, so base:SetAttributes:x, which a driver handles as base:SetAttributes, needs the same permissions
      PermissionExtractor extractor = extractors.get(AuthzUtil.namedType(message.getMessageType()));
      return extractor == null ? fallbackExtractor : extractor;
   }
}

