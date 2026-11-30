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

/**
 * A complete response from an {@link HttpHandler}. The body is sent as UTF-8.
 */
public final class HttpServerResponse {
   public static final String TEXT_HTML = "text/html; charset=UTF-8";
   public static final String APPLICATION_JSON = "application/json; charset=UTF-8";

   private static final String PAGE_START =
      "<!DOCTYPE html PUBLIC \"-//W3C//DTD HTML 4.0 Frameset//EN\">" +
      "<html><head></head><body>";
   private static final String PAGE_END = "</body></html>";

   private final int status;
   private final String contentType;
   private final String body;
   private final boolean closeConnection;

   private HttpServerResponse(int status, String contentType, String body, boolean closeConnection) {
      this.status = status;
      this.contentType = contentType;
      this.body = body;
      this.closeConnection = closeConnection;
   }

   public static HttpServerResponse of(int status, String contentType, String body) {
      return new HttpServerResponse(status, contentType, body, false);
   }

   public static HttpServerResponse ok(String contentType, String body) {
      return of(200, contentType, body);
   }

   /** A bare HTML page whose body is the given text. */
   public static HttpServerResponse page(int status, String text) {
      return of(status, TEXT_HTML, PAGE_START + text + PAGE_END);
   }

   public static HttpServerResponse notFound() {
      return page(404, "404 - NOT FOUND");
   }

   /** The error page for any status: the 404 page for 404, the bare code otherwise. */
   public static HttpServerResponse error(int status) {
      return status == 404 ? notFound() : page(status, String.valueOf(status));
   }

   /** The same response, with "Connection: close" and the connection closed after it. */
   public HttpServerResponse closeConnection() {
      return new HttpServerResponse(status, contentType, body, true);
   }

   public int getStatus() {
      return status;
   }

   public String getContentType() {
      return contentType;
   }

   public String getBody() {
      return body;
   }

   public boolean isCloseConnection() {
      return closeConnection;
   }
}
