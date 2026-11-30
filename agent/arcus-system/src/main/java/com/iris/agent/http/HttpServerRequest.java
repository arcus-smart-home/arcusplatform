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
package com.iris.agent.http;

import java.util.Collections;
import java.util.List;
import java.util.Map;

import org.eclipse.jdt.annotation.Nullable;

/**
 * The parts of a request that the hub's handlers need.
 */
public final class HttpServerRequest {
   private final String method;
   private final String path;
   private final @Nullable String pathInfo;
   private final Map<String, List<String>> parameters;

   public HttpServerRequest(String method, String path, @Nullable String pathInfo, Map<String, List<String>> parameters) {
      this.method = method;
      this.path = path;
      this.pathInfo = pathInfo;
      this.parameters = Collections.unmodifiableMap(parameters);
   }

   /** GET or HEAD; the server answers anything else itself with 405. */
   public String getMethod() {
      return method;
   }

   /** The decoded path, without the query string. */
   public String getPath() {
      return path;
   }

   /**
    * For a handler registered with {@link HttpServer#registerPrefix}, the part
    * of the path after the prefix ("/device.xml" for "/upnp/device.xml", ""
    * for "/upnp" itself). Null for a handler registered for an exact path.
    */
   @Nullable
   public String getPathInfo() {
      return pathInfo;
   }

   /** Query parameters, decoded. A key given without a value maps to "". */
   public Map<String, List<String>> getParameters() {
      return parameters;
   }

   /** The first value of a query parameter, or null if it is absent. */
   @Nullable
   public String getParameter(String name) {
      List<String> values = parameters.get(name);
      return (values == null || values.isEmpty()) ? null : values.get(0);
   }
}
