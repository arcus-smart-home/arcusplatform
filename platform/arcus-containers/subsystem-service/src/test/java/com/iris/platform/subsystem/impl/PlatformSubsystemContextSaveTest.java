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
package com.iris.platform.subsystem.impl;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.Date;
import java.util.Map;
import java.util.UUID;

import org.easymock.Capture;
import org.easymock.CaptureType;
import org.easymock.EasyMock;
import org.junit.Before;
import org.junit.Test;
import org.slf4j.LoggerFactory;

import com.datastax.oss.driver.api.core.DriverTimeoutException;
import com.iris.core.platform.PlatformMessageBus;
import com.iris.io.json.JSON;
import com.iris.messages.PlatformMessage;
import com.iris.messages.capability.AlarmSubsystemCapability;
import com.iris.messages.capability.Capability;
import com.iris.messages.model.subs.AlarmSubsystemModel;
import com.iris.messages.model.test.ModelFixtures;
import com.iris.messages.type.Population;
import com.iris.platform.model.ModelEntity;
import com.iris.platform.subsystem.SubsystemDao;

/**
 * A commit broadcasts the change before saving it, so a failed save is kept and retried
 * on the next commit. Subsystem variables (timeouts, state machine state) are left out
 * of the broadcast, but have to be in the retry, or they are lost until the next time
 * the subsystem happens to set them.
 */
public class PlatformSubsystemContextSaveTest {
   private static final String TIMEOUT = "_subvars:timeout";
   private static final String OTHER = "_subvars:other";

   private final UUID placeId = UUID.randomUUID();

   private SubsystemDao dao;
   private ModelEntity entity;
   private PlatformSubsystemContext<AlarmSubsystemModel> context;
   private final Capture<PlatformMessage> sent = Capture.newInstance(CaptureType.ALL);

   @Before
   public void setUp() throws Exception {
      dao = EasyMock.createMock(SubsystemDao.class);
      PlatformMessageBus bus = EasyMock.createNiceMock(PlatformMessageBus.class);
      EasyMock.expect(bus.send(EasyMock.capture(sent))).andReturn(null).anyTimes();
      EasyMock.replay(bus);

      entity = new ModelEntity(ModelFixtures.buildSubsystemAttributes(placeId, AlarmSubsystemCapability.NAMESPACE).create());
      entity.setCreated(new Date());
      context =
            PlatformSubsystemContext
               .builder()
               .withAccountId(UUID.randomUUID())
               .withPlaceId(placeId)
               .withPopulation(Population.NAME_GENERAL)
               .withLogger(LoggerFactory.getLogger(PlatformSubsystemContextSaveTest.class))
               .withPlatformBus(bus)
               .withModels(new PlatformSubsystemModelStore())
               .withSubsystemDao(dao)
               .build(AlarmSubsystemModel.class, entity);
   }

   @Test
   public void testAVariableIsRetriedAfterAFailedSave() {
      Capture<Map<String, Object>> retried = expectFailedSaveThenRetry();

      context.setVariable("timeout", 1765000000000L);
      context.commit();
      context.setVariable("other", "next");
      context.commit();

      EasyMock.verify(dao);
      assertEquals(JSON.toJson(1765000000000L), retried.getValue().get(TIMEOUT));
   }

   @Test
   public void testVariablesAndAttributesAreRetriedTogether() {
      Capture<Map<String, Object>> retried = expectFailedSaveThenRetry();

      AlarmSubsystemModel.setAlarmState(context.model(), AlarmSubsystemCapability.ALARMSTATE_ALERTING);
      context.setVariable("timeout", 1765000000000L);
      context.commit();
      context.setVariable("other", "next");
      context.commit();

      EasyMock.verify(dao);
      assertEquals(AlarmSubsystemCapability.ALARMSTATE_ALERTING, retried.getValue().get(AlarmSubsystemCapability.ATTR_ALARMSTATE));
      assertEquals(JSON.toJson(1765000000000L), retried.getValue().get(TIMEOUT));
   }

   @Test
   public void testAClearedVariableIsClearedByTheRetry() {
      context.setVariable("timeout", 1765000000000L);
      entity.commit();
      Capture<Map<String, Object>> retried = expectFailedSaveThenRetry();

      context.setVariable("timeout", null);
      context.commit();
      context.setVariable("other", "next");
      context.commit();

      EasyMock.verify(dao);
      assertTrue(retried.getValue().toString(), retried.getValue().containsKey(TIMEOUT));
      assertNull(retried.getValue().get(TIMEOUT));
   }

   @Test
   public void testVariablesStayOutOfTheValueChange() {
      EasyMock.expect(dao.save(EasyMock.same(entity), EasyMock.isNull())).andReturn(new Date());
      EasyMock.replay(dao);

      AlarmSubsystemModel.setAlarmState(context.model(), AlarmSubsystemCapability.ALARMSTATE_ALERTING);
      context.setVariable("timeout", 1765000000000L);
      context.commit();

      EasyMock.verify(dao);
      assertEquals(1, sent.getValues().size());
      Map<String, Object> changed = sent.getValue().getValue().getAttributes();
      assertEquals(Capability.EVENT_VALUE_CHANGE, sent.getValue().getMessageType());
      assertTrue(changed.toString(), changed.containsKey(AlarmSubsystemCapability.ATTR_ALARMSTATE));
      assertFalse(changed.toString(), changed.containsKey(TIMEOUT));
   }

   /** The first save fails as a timed-out write would; returns what the next one retries. */
   private Capture<Map<String, Object>> expectFailedSaveThenRetry() {
      Capture<Map<String, Object>> retried = Capture.newInstance();
      EasyMock.expect(dao.save(EasyMock.same(entity), EasyMock.isNull()))
            .andThrow(new DriverTimeoutException("Query timed out after PT12S"));
      EasyMock.expect(dao.save(EasyMock.same(entity), EasyMock.capture(retried)))
            .andAnswer(() -> {
               // the variable changed in this commit is saved from the entity, not the retry
               assertTrue(entity.getDirtyAttributeNames().contains(OTHER));
               return new Date();
            });
      EasyMock.replay(dao);
      return retried;
   }
}
