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
/**
 * 
 */
package com.iris.oculus.modules.place;

import java.util.Map;
import java.util.UUID;

import javax.inject.Inject;
import javax.inject.Singleton;

import com.iris.capability.util.Addresses;
import com.iris.client.IrisClientFactory;
import com.iris.client.capability.PairingSubsystem;
import com.iris.client.event.ListenerRegistration;
import com.iris.client.model.DeviceModel;
import com.iris.client.model.ModelAddedEvent;
import com.iris.client.model.ModelChangedEvent;
import com.iris.client.model.PlaceMonitorSubsystemModel;
import com.iris.client.model.Store;
import com.iris.client.model.SubsystemModel;
import com.iris.oculus.util.CallbackRegistration;

/**
 * 
 */
@Singleton
public class PlaceAddDevicesController {
   private Store<DeviceModel> devices;
   private Store<SubsystemModel> subStore;
   
   private CallbackRegistration<Callback> callbacks = new CallbackRegistration<>(Callback.class);
   
   private boolean pairing = false;
   
   @Inject
   public PlaceAddDevicesController() {
      this.subStore = IrisClientFactory.getStore(SubsystemModel.class);
      this.subStore.addListener(ModelChangedEvent.class, (event) -> {
         onPlaceMonPairingChanged(event);
      });

      this.devices = IrisClientFactory.getStore(DeviceModel.class);
      this.devices.addListener(ModelAddedEvent.class, (event) -> onDeviceAdded(event));
   }

   protected void onPlaceMonPairingChanged(ModelChangedEvent event) {
      Map<String,Object>changes=event.getChangedAttributes();
      if(changes.containsKey(PlaceMonitorSubsystemModel.ATTR_PAIRINGSTATE)){
         if(PlaceMonitorSubsystemModel.PAIRINGSTATE_PAIRING.equals(changes.get(PlaceMonitorSubsystemModel.ATTR_PAIRINGSTATE))){
            pairing = true;
            callbacks.delegate().showPairing();   
         }
         else{
            pairing = false;
            callbacks.delegate().hidePairing();   
         }
      }
   }   
   
   protected void onDeviceAdded(ModelAddedEvent event) {
      if(pairing) {
         callbacks.delegate().deviceAdded((DeviceModel) event.getModel());
      }
   }
   
   /**
    * Stops the hub searching for devices, if the place is still pairing.
    * Closing the pairing dialog used to send place:StopAddingDevices; this
    * asks the pairing subsystem instead.
    */
   public void stopSearching() {
      UUID placeId = IrisClientFactory.getClient().getActivePlace();
      if(!pairing || placeId == null) {
         return;
      }
      PairingSubsystem.StopSearchingRequest request = new PairingSubsystem.StopSearchingRequest();
      request.setAddress(Addresses.toObjectAddress(PairingSubsystem.NAMESPACE, placeId.toString()));
      IrisClientFactory.getClient().request(request);
   }

   public ListenerRegistration addCallback(Callback callback) {
      return callbacks.register(callback);
   }
   
   public interface Callback {
      
      public void showPairing();
      
      public void hidePairing();
      
      public void deviceAdded(DeviceModel model);
   }
}

