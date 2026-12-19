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
package com.iris.client.server;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.List;
import java.util.stream.Collectors;

import org.junit.Test;

import com.google.common.collect.ImmutableSet;
import com.google.inject.spi.Element;
import com.google.inject.spi.Elements;
import com.google.inject.spi.Message;

public class ClientServerModuleDisabledHandlersTest {

   @Test
   public void testNothingDisabledIsNotAnError() {
      assertEquals(0, errors("").size());
   }

   @Test
   public void testKnownHandlersAreNotAnError() {
      assertEquals(0, errors("CreateAccountRESTHandler, AppLaunchHandler,WebRunHandler,").size());
   }

   @Test
   public void testMisspelledHandlerIsAnError() {
      List<String> errors = errors("CreateAccountRESTHandler,CreateAcountRESTHandler");

      assertEquals(1, errors.size());
      assertTrue(errors.get(0), errors.get(0).contains("[CreateAcountRESTHandler]"));
      // the error lists what could have been meant
      assertTrue(errors.get(0), errors.get(0).contains("CreateAccountRESTHandler,"));
   }

   @Test
   public void testNamesAreCaseSensitive() {
      List<String> errors = errors("createaccountresthandler");

      assertEquals(1, errors.size());
      assertTrue(errors.get(0), errors.get(0).contains("[createaccountresthandler]"));
   }

   @Test
   public void testHandlerThatIsAlwaysOnIsAnError() {
      // bound without the switch, so listing it would have done nothing
      List<String> errors = errors("SessionLogin,CheckPage");

      assertEquals(1, errors.size());
      assertTrue(errors.get(0), errors.get(0).contains("[CheckPage, SessionLogin]"));
   }

   @Test
   public void testUnknownDisabledHandlers() {
      assertEquals(
         ImmutableSet.of("C"),
         ClientServerModule.unknownDisabledHandlers(ImmutableSet.of("A", "C"), ImmutableSet.of("A", "B"))
      );
      assertEquals(
         ImmutableSet.of(),
         ClientServerModule.unknownDisabledHandlers(ImmutableSet.of(), ImmutableSet.of("A", "B"))
      );
   }

   private static List<String> errors(String disabledHandlers) {
      ClientServerModule module = new ClientServerModule(null, null, null);
      module.setDisabledHandlers(disabledHandlers);
      // runs configure() without building the injector
      List<Element> elements = Elements.getElements(module);
      return elements.stream()
         .filter(Message.class::isInstance)
         .map(element -> ((Message) element).getMessage())
         .collect(Collectors.toList());
   }
}
