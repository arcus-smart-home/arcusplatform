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
package com.iris.platform.alarm.service;

import java.util.UUID;

import org.easymock.EasyMock;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.iris.common.alarm.AlertType;
import com.iris.messages.model.Place;
import com.iris.platform.alarm.incident.AlarmIncident;
import com.iris.platform.alarm.incident.AlarmIncidentDAO;
import com.iris.platform.alarm.notification.strategy.NotificationConstants;
import com.iris.platform.alarm.notification.strategy.NotificationStrategy;
import com.iris.platform.alarm.notification.strategy.NotificationStrategyRegistry;

public class IvrNotificationAcknowledgedHandlerTest {

   private NotificationStrategyRegistry registry;
   private NotificationStrategy strategy;
   private AlarmIncidentDAO incidentDao;
   private IvrNotificationAcknowledgedHandler handler;
   private Place place;
   private AlarmIncident incident;

   @Before
   public void setUp() {
      registry = EasyMock.createMock(NotificationStrategyRegistry.class);
      strategy = EasyMock.createMock(NotificationStrategy.class);
      incidentDao = EasyMock.createMock(AlarmIncidentDAO.class);
      handler = new IvrNotificationAcknowledgedHandler(registry, incidentDao);

      place = new Place();
      place.setId(UUID.randomUUID());
      incident = AlarmIncident.builder()
            .withId(UUID.randomUUID())
            .withPlaceId(place.getId())
            .withAlert(AlertType.PANIC)
            .withMonitoringState(AlarmIncident.MonitoringState.NONE)
            .build();
   }

   @After
   public void tearDown() {
      EasyMock.verify(registry, strategy, incidentDao);
   }

   @Test
   public void testSecurityAcknowledgementStopsTheSecurityCallTree() {
      expectAcknowledge(AlertType.SECURITY);
      handler.onIvrAcknowledged(place, NotificationConstants.SECURITY_KEY);
   }

   @Test
   public void testPanicAcknowledgementStopsThePanicCallTree() {
      expectAcknowledge(AlertType.PANIC);
      handler.onIvrAcknowledged(place, NotificationConstants.PANIC_KEY);
   }

   @Test
   public void testAcknowledgementOfAPanicSetOffByARuleStopsThePanicCallTree() {
      expectAcknowledge(AlertType.PANIC);
      handler.onIvrAcknowledged(place, String.format(NotificationConstants.KEY_TEMPLATE_FOR_TRIGGER_RULE, "panic"));
   }

   @Test
   public void testAcknowledgementOfAnAlarmCalledInParallelIsIgnored() {
      EasyMock.replay(registry, strategy, incidentDao);
      handler.onIvrAcknowledged(place, NotificationConstants.SMOKE_KEY);
      handler.onIvrAcknowledged(place, NotificationConstants.CO_KEY);
      handler.onIvrAcknowledged(place, NotificationConstants.WATER_KEY);
   }

   @Test
   public void testAcknowledgementWithoutAKeyIsIgnored() {
      EasyMock.replay(registry, strategy, incidentDao);
      handler.onIvrAcknowledged(place, null);
   }

   @Test
   public void testAcknowledgementWithoutACurrentIncidentDoesNothing() {
      EasyMock.expect(incidentDao.current(place.getId())).andReturn(null);
      EasyMock.replay(registry, strategy, incidentDao);
      handler.onIvrAcknowledged(place, NotificationConstants.PANIC_KEY);
   }

   private void expectAcknowledge(AlertType type) {
      EasyMock.expect(incidentDao.current(place.getId())).andReturn(incident);
      EasyMock.expect(registry.forPlace(place)).andReturn(strategy);
      strategy.acknowledge(incident.getAddress(), type);
      EasyMock.expectLastCall();
      EasyMock.replay(registry, strategy, incidentDao);
   }
}
