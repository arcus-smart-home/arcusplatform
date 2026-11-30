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

import com.iris.agent.hal.IrisHal;
import com.iris.agent.http.HttpHandler;
import com.iris.agent.http.HttpServerRequest;
import com.iris.agent.http.HttpServerResponse;

final class IrisUpnpHandler implements HttpHandler {
   // UPnP Device Architecture 1.0 gives the description's type exactly so.
   static final String TEXT_XML = "text/xml; charset=\"utf-8\"";

   @Override
   public HttpServerResponse handle(HttpServerRequest req) {
      if ("/device.xml".equals(req.getPathInfo())) {
         return handleDevice();
      }

      return HttpServerResponse.notFound().closeConnection();
   }

   protected HttpServerResponse handleDevice() {
      String ip = IrisHal.getPrimaryIP();
      String model = IrisHal.getModel();
      String vendor = IrisHal.getVendor();

      return HttpServerResponse.ok(TEXT_XML,
         "<root xmlns=\"urn:schemas-upnp-org:device-1-0\">" +
            "<specVersion>" +
               "<major>1</major>" +
               "<minor>0</minor>" +
            "</specVersion>" +
            "<URLBase>http://" + ip + ":8080/upnp</URLBase>" +
            "<device>" +
               "<deviceType>urn:schemas-upnp-org:device:Basic:1</deviceType>" +
               "<friendlyName>Iris Hub</friendlyName>" +
               "<manufacturer>" + vendor + "</manufacturer>" +
               "<modelDescription>Iris Home Automation Hub</modelDescription>" +
               "<modelName>Iris " + model + " Hub</modelName>" +
               "<modelNumber>" + model + "</modelNumber>" +
               "<UDN>uuid:" + IrisUpnpService.uuid + "</UDN>" +
               "<presentationURL>http://" + ip + ":8080</presentationURL>" +
            "</device>" +
         "</root>"
      ).closeConnection();
   }
}
