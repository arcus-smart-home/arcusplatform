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
package com.iris.agent.upnp;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.Collections;

import org.junit.Test;

import com.iris.agent.http.HttpServerRequest;
import com.iris.agent.http.HttpServerResponse;

public class IrisUpnpHandlerTest {

   @Test
   public void anythingButTheDescriptionIsNotFoundAndCloses() {
      for (String pathInfo : new String[] { "", "/", "/other.xml", "/device.xml/x" }) {
         HttpServerResponse rsp = new IrisUpnpHandler().handle(
            new HttpServerRequest("GET", "/upnp" + pathInfo, pathInfo, Collections.emptyMap()));

         assertEquals(pathInfo, 404, rsp.getStatus());
         assertTrue(pathInfo, rsp.isCloseConnection());
      }
   }
}
