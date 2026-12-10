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
package com.iris.platform.alarm.notification.strategy;

import com.google.inject.Inject;
import com.google.inject.Singleton;
import com.iris.common.alarm.AlertType;
import com.iris.messages.address.Address;
import com.iris.platform.alarm.history.ModelLoader;
import com.iris.platform.alarm.incident.Trigger;
import com.iris.platform.alarm.notification.calltree.CallTreeContext;
import com.iris.platform.alarm.notification.calltree.CallTreeDAO;
import com.iris.platform.alarm.notification.calltree.CallTreeExecutor;

@Singleton
public class PremiumNotificationStrategy extends BaseNotificationStrategy {

	
   @Inject
   public PremiumNotificationStrategy(
      NotificationStrategyConfig config,
      CallTreeExecutor callTreeExecutor,
      CallTreeDAO callTreeDao,
      ModelLoader modelLoader
   ) {
      super(config, callTreeExecutor, callTreeDao, modelLoader);
   }

   @Override
   protected void doNotify(CallTreeContext.Builder contextBuilder, Trigger trigger) {
      switch(trigger.getAlarm()) {
         case CO:
         case SMOKE:
         case WATER:
            getCallTreeExecutor().notifyParallel(contextBuilder.build());
            break;
         case SECURITY:
         case PANIC:
            getCallTreeExecutor().startSequential(contextBuilder.build());
            break;
      }
   }

   @Override
   public boolean doCancel(Address incidentAddress) {
      // stop every call tree for the incident; they are keyed by the message they send, which
      // depends on what triggered the alarm (a rule triggered panic sends alarm.panic.triggered.rule)
      getCallTreeExecutor().stopSequential(incidentAddress);
      return true;
   }

   @Override
   public void acknowledge(Address incidentAddress, AlertType type) {
      switch(type) {
         case SECURITY:
         case PANIC:
            stopSequential(incidentAddress, type);
            break;
         default:
            break;
      }
   }

   private void stopSequential(Address incidentAddress, AlertType type) {
      // the call tree was started with whichever of these keys matched its trigger, see getMessageKeyForTrigger
      String alarm = type.name().toLowerCase();
      getCallTreeExecutor().stopSequential(incidentAddress, String.format(NotificationConstants.KEY_TEMPLATE_FOR_TRIGGER, alarm));
      getCallTreeExecutor().stopSequential(incidentAddress, String.format(NotificationConstants.KEY_TEMPLATE_FOR_TRIGGER_RULE, alarm));
   }
}

