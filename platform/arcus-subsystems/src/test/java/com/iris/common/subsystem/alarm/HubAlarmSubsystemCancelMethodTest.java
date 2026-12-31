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
package com.iris.common.subsystem.alarm;

import java.util.UUID;

import org.easymock.EasyMock;
import org.junit.Test;

import com.iris.common.subsystem.alarm.smoke.SmokeAlarm;
import com.iris.messages.address.Address;
import com.iris.messages.capability.AlarmIncidentCapability;
import com.iris.messages.capability.PersonCapability;
import com.iris.messages.model.serv.AlarmIncidentModel;
import com.iris.messages.service.AlarmService;

/**
 * Every cancel the hub alarm sends must carry a method the alarm service accepts, including the
 * ones the platform starts itself.
 */
public class HubAlarmSubsystemCancelMethodTest extends HubAlarmSubsystemTestCase {

   @Test
   public void testHubWithoutIncidentCancelsPlatformIncidentAsApp() throws Exception {
      // the platform is alerting, but the hub reports it has no alarm and no incident
      stageSubsystemAlerting(SmokeAlarm.NAME);
      expectCancel(true, AlarmService.CancelAlertRequest.METHOD_APP);

      start();

      assertClearing();
      verify();
   }

   @Test
   public void testCancelRetryWithoutRecordedMethodUsesApp() throws Exception {
      // a cancel in progress whose method was never recorded
      stageSubsystemClearing(Address.platformService(UUID.randomUUID(), PersonCapability.NAMESPACE), clientAddress);
      context.setVariable(AlarmUtil.VAR_CANCELMETHOD, null);
      // once when the subsystem starts, again when the cancel timeout fires
      expectCancel(false, AlarmService.CancelAlertRequest.METHOD_APP);
      expectCancel(false, AlarmService.CancelAlertRequest.METHOD_APP);

      start();
      subsystem.onEvent(timeout(AlarmUtil.TO_CANCEL), context);

      verify();
   }

   private void expectCancel(boolean noActor, String method) {
      AlarmIncidentModel incident = stageAlertingAlarmIncident(SmokeAlarm.NAME);
      incident.setAlertState(AlarmIncidentCapability.ALERTSTATE_CANCELLING);
      incident.setPlatformState(AlarmIncidentCapability.PLATFORMSTATE_CANCELLING);
      EasyMock
         .expect(
               incidentService.cancel(
                     EasyMock.eq(context),
                     EasyMock.eq(incidentAddress.getRepresentation()),
                     noActor ? EasyMock.<Address>isNull() : EasyMock.<Address>anyObject(),
                     EasyMock.eq(method)
               )
         )
         .andReturn(incident);
   }
}
