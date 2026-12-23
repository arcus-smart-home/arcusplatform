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
package com.iris.platform.services.person.handlers;

import static org.junit.Assert.assertEquals;

import java.util.Collections;
import java.util.UUID;

import org.junit.Before;
import org.junit.Test;

import com.iris.messages.MessageBody;
import com.iris.messages.PlatformMessage;
import com.iris.messages.address.Address;
import com.iris.messages.capability.PersonCapability;
import com.iris.messages.capability.PersonCapability.GetSecurityAnswersRequest;
import com.iris.messages.capability.PersonCapability.GetSecurityAnswersResponse;
import com.iris.messages.capability.PersonCapability.SetSecurityAnswersRequest;
import com.iris.messages.model.Fixtures;
import com.iris.messages.model.Person;

/** Security questions are no longer kept, but apps written before that still send and ask for them. */
public class SecurityAnswersHandlersTest {
   private Person person;

   @Before
   public void setUp() {
      // the fixture person has answers, as someone loaded by an older build would
      person = Fixtures.createPerson();
      person.setId(UUID.randomUUID());
   }

   private PlatformMessage request(MessageBody body) {
      return PlatformMessage.buildRequest(body, Fixtures.createClientAddress(), Address.fromString(person.getAddress())).create();
   }

   @Test
   public void testSettingAnswersSucceedsAndKeepsNothing() {
      Person before = person.copy();
      MessageBody body = SetSecurityAnswersRequest.builder()
            .withSecurityQuestion1("question1").withSecurityAnswer1("an answer")
            .withSecurityQuestion2("question2").withSecurityAnswer2("another")
            .build();

      MessageBody response = new SetSecurityAnswersHandler().handleRequest(person, request(body));

      assertEquals(MessageBody.emptyMessage(), response);
      assertEquals(before, person);
   }

   @Test
   public void testSettingNoAnswersSucceedsToo() {
      assertEquals(MessageBody.emptyMessage(),
            new SetSecurityAnswersHandler().handleRequest(person, request(SetSecurityAnswersRequest.builder().build())));
   }

   @Test
   public void testNoAnswersAreReturned() {
      MessageBody response = new GetSecurityAnswersHandler().handleRequest(person, request(GetSecurityAnswersRequest.instance()));

      assertEquals(GetSecurityAnswersResponse.NAME, response.getMessageType());
      assertEquals(Collections.emptyMap(), GetSecurityAnswersResponse.getSecurityAnswers(response));
   }

   @Test
   public void testTheSecurityQuestionStepAlwaysCountsAsDone() {
      assertEquals(3, new Person().getSecurityAnswerCount());
      assertEquals(3, person.getSecurityAnswerCount());
   }

   @Test
   public void testTheRequestNamesAreUnchanged() {
      assertEquals(PersonCapability.SetSecurityAnswersRequest.NAME, new SetSecurityAnswersHandler().getMessageType());
      assertEquals(PersonCapability.GetSecurityAnswersRequest.NAME, new GetSecurityAnswersHandler().getMessageType());
   }
}
