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
package com.iris.platform.subsystem.pairing;

import java.util.Date;
import java.util.concurrent.TimeUnit;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.google.common.collect.ImmutableMap;
import com.iris.common.subsystem.SubsystemUtils;
import com.iris.messages.ErrorEvent;
import com.iris.messages.MessageBody;
import com.iris.messages.PlatformMessage;
import com.iris.messages.address.Address;
import com.iris.messages.capability.HubCapability;
import com.iris.messages.capability.HubCapability.PairingRequestRequest;
import com.iris.messages.capability.HubCapability.UnpairingRequestRequest;
import com.iris.messages.capability.HubZwaveCapability.S2PinFinishedEvent;
import com.iris.messages.capability.HubZwaveCapability.S2PinRequiredEvent;
import com.iris.messages.capability.PairingSubsystemCapability;
import com.iris.messages.capability.PairingSubsystemCapability.SearchRequest;
import com.iris.messages.errors.Errors;
import com.iris.messages.event.MessageReceivedEvent;
import com.iris.messages.model.Model;
import com.iris.messages.model.test.ModelFixtures;
import com.iris.platform.pairing.PairingDuration;
import com.iris.platform.subsystem.pairing.state.PairingStateName;
import com.iris.platform.subsystem.pairing.state.PairingSubsystemTestCase;
import com.iris.prodcat.ProductCatalogEntry;

/**
 * The pairing subsystem keeps the hub's pairing window in step with the search:
 * it follows the hub out of pairing mode, asks it again when its window closes
 * before the search's, stops or puts into a known mode a hub that comes back
 * online, and a request the hub never answers doesn't steer what happens next.
 */
public class HubLeavesPairingTest extends PairingSubsystemTestCase {
   private static final int TEN_DAYS_MS = (int) TimeUnit.DAYS.toMillis(10);
   private static final int FIVE_MINUTES_MS = (int) TimeUnit.MINUTES.toMillis(5);

   private long requestTimeoutMs;

   @Before
   public void saveConfig() {
      // PairingUtils holds on to the first PairingConfig it finds, so change that one and put it back
      requestTimeoutMs = PairingUtils.config().getRequestTimeoutMs();
   }

   @After
   public void restoreConfig() {
      PairingUtils.config().setRequestTimeoutMs(requestTimeoutMs);
   }

   //////////
   // The hub leaving pairing mode
   //////////

   @Test
   public void testHubBackToNormalNearTheEndOfTheSearchEndsIt() throws Exception {
      Model hub = stageHubSearch(productBuilder().zigbee().build());
      searchEndsIn(TimeUnit.SECONDS.toMillis(10));

      hubState(hub, HubCapability.STATE_NORMAL);

      assertIdle();
      // it has already stopped, so there is nothing to tell it
      assertNoRequests();
      assertNoHubRequestsSent();
   }

   @Test
   public void testHubBackToNormalWithTheSearchGoingOnIsAskedForTheRest() throws Exception {
      Model hub = stageHubSearch(productBuilder().zigbee().build());
      long remaining = remainingMs();

      hubState(hub, HubCapability.STATE_NORMAL);

      assertSearchingHubNotFound(productAddress);
      // it is at NORMAL, so it takes a new START with a new timer and needs no STOP
      assertNoRequests();
      assertStartForTheRest(hub, popRequest(), remaining);
   }

   @Test
   public void testHubBackToNormalLeavesACloudSearchAlone() throws Exception {
      Model hub = addModel(ModelFixtures.buildHubAttributes().put(HubCapability.ATTR_STATE, HubCapability.STATE_PAIRING).create());
      expectLoadProductAndReturn(productIpcd()).anyTimes();
      expectCurrentProductAndReturn(productIpcd()).anyTimes();
      replay();
      stageSearchingIpcd();
      assertBridgePairingRequest(popRequest());

      hubState(hub, HubCapability.STATE_NORMAL);

      assertSearchingCloudNotFound(productAddress);
      assertNoHubRequestsSent();
   }

   @Test
   public void testHubLeavingPairingOrComingBackLeavesAMockSearchAlone() throws Exception {
      Model hub = stageHubSearch(productBuilder().zigbee().build());
      PairingUtils.setMockPairing(context);
      commit();

      hubState(hub, HubCapability.STATE_NORMAL);
      hubState(hub, HubCapability.STATE_DOWN);
      hubState(hub, HubCapability.STATE_NORMAL);

      // a mock search never put the hub in pairing mode, so it isn't asked to now
      assertSearchingHubNotFound(productAddress);
      assertNoRequests();
      assertNoHubRequestsSent();
   }

   @Test
   public void testHubBackToNormalLeavesThePairingStepsAlone() throws Exception {
      expectLoadProductAndReturn(productZigbee()).anyTimes();
      expectCurrentProductAndReturn(productZigbee()).anyTimes();
      replay();
      Model hub = stagePairingStepsHub();

      hubState(hub, HubCapability.STATE_NORMAL);

      // searching from here sends START_PAIRING again
      assertPairingStepsHub(productAddress);
      assertNoHubRequestsSent();
   }

   //////////
   // The window from the steps screens closing before the search's
   //////////

   @Test
   public void testSearchFromTheStepsIsRenewedWhenTheStepsWindowCloses() throws Exception {
      Model hub = stageSearchFromTheSteps();
      long remaining = remainingMs();

      // the hub kept the timer StartPairing gave it, so its window closes first
      hubState(hub, HubCapability.STATE_NORMAL);

      assertSearchingHubNotFound(productAddress);
      assertNoRequests();
      SendAndExpect renewal = popRequest();
      assertStartForTheRest(hub, renewal, remaining);
      // asking for what the search asked for
      assertEquals(Boolean.TRUE, PairingRequestRequest.getS2PinEntry(renewal.getMessage()));

      renewal.getAction().onResponse(context, buildStartPairingResponse(hub.getAddress()));
      hubState(hub, HubCapability.STATE_PAIRING);
      assertSearchingHubNotFound(productAddress);
      assertFalse(PairingUtils.getHubPairingInfo(context).isPresent());
   }

   @Test
   public void testRenewedWindowClosingWithTheSearchEndsIt() throws Exception {
      Model hub = stageRenewedSearch();
      searchEndsIn(TimeUnit.SECONDS.toMillis(2));

      hubState(hub, HubCapability.STATE_NORMAL);

      assertIdle();
      assertNoRequests();
      assertNoHubRequestsSent();
   }

   @Test
   public void testHubLeavingARenewedWindowEarlyEndsTheSearch() throws Exception {
      Model hub = stageRenewedSearch();

      // with minutes of the search left: something stopped it, or it can't stay in pairing mode
      hubState(hub, HubCapability.STATE_NORMAL);

      assertIdle();
      assertNoRequests();
      assertNoHubRequestsSent();
   }

   @Test
   public void testRenewalTheHubRefusesEndsTheSearch() throws Exception {
      Model hub = stageSearchFromTheSteps();
      hubState(hub, HubCapability.STATE_NORMAL);
      SendAndExpect renewal = popRequest();

      renewal.getAction().onResponse(context, errorFromHub(hub));

      assertIdle();
      // what the request asked for is stopped, as one that got no answer may still reach the hub, which
      // after a refusal does nothing
      assertStopPairingRequestSent(hub.getAddress());
      assertNotContainsRequestMessageWithAttrs(UnpairingRequestRequest.NAME, ImmutableMap.of());
      assertNoHubRequestsSent();
   }

   @Test
   public void testSearchingAgainAllowsAnotherRenewal() throws Exception {
      Model hub = stageRenewedSearch();

      // a client's Search lets the hub be asked once more, since it keeps an open window's timer for one
      search(productAddress, ImmutableMap.of());
      SendAndExpect again = popRequest();
      assertStartPairingRequestSent(hub.getAddress(), again);
      again.getAction().onResponse(context, buildStartPairingResponse(hub.getAddress()));
      long remaining = remainingMs();

      hubState(hub, HubCapability.STATE_NORMAL);

      assertSearchingHubNotFound(productAddress);
      assertStartForTheRest(hub, popRequest(), remaining);
   }

   //////////
   // A deliberate stop
   //////////

   @Test
   public void testStopSearchingIsNotUndone() throws Exception {
      Model hub = stageHubSearch(productBuilder().zigbee().build());

      stopSearching();
      assertIdle();
      assertStopPairingRequestSent(hub.getAddress());
      hubState(hub, HubCapability.STATE_NORMAL);

      assertIdle();
      assertNoHubRequestsSent();
   }

   @Test
   public void testStopSearchingWhileARenewalIsOnItsWayStopsTheHub() throws Exception {
      Model hub = stageSearchFromTheSteps();
      hubState(hub, HubCapability.STATE_NORMAL);
      SendAndExpect renewal = popRequest();
      assertNoRequests();

      // the hub reports NORMAL, but it will still act on the START
      stopSearching();

      assertIdle();
      assertStopPairingRequestSent(hub.getAddress());
      assertNotContainsRequestMessageWithAttrs(UnpairingRequestRequest.NAME, ImmutableMap.of());

      renewal.getAction().onResponse(context, buildStartPairingResponse(hub.getAddress()));
      hubState(hub, HubCapability.STATE_PAIRING);
      assertIdle();
      assertNoHubRequestsSent();
   }

   @Test
   public void testHubBetweenPairingAndUnpairingDoesNotEndAFactoryReset() throws Exception {
      Model hub = stageHubSearch(productZWave());

      // stopping pairing to start unpairing takes the hub through NORMAL
      factoryReset();
      assertStopPairingRequestSent(hub.getAddress());
      SendAndExpect request = popRequest();
      assertStartUnpairingRequestSent(hub.getAddress(), request);
      hubState(hub, HubCapability.STATE_NORMAL);
      hubState(hub, HubCapability.STATE_UNPAIRING);

      request.getAction().onResponse(context, buildStartUnpairingResponse(hub.getAddress()));

      assertFactoryResetZWave(productAddress);
      // the NORMAL on the way didn't send pairing back
      assertNoHubRequestsSent();
   }

   @Test
   public void testFactoryResetTheHubRefusesDoesNotStartTheResetSteps() throws Exception {
      Model hub = stageHubSearch(productZWave());
      factoryReset();
      SendAndExpect request = popRequest();
      assertStartUnpairingRequestSent(hub.getAddress(), request);

      request.getAction().onResponse(context, errorFromHub(hub));

      // it was taken for success before, and moved to the reset steps in HUB_UNPAIRING mode
      assertSearchingHubNotFound(productAddress);
      assertEquals(ErrorEvent.MESSAGE_TYPE, responses.getValues().get(responses.getValues().size() - 1).getMessageType());
      // and the hub never entered unpairing for it, so no window is the subsystem's
      assertFalse(PairingUtils.isHubUnpairingOwned(context));
   }

   //////////
   // A request to the hub that is waiting for its answer
   //////////

   @Test
   public void testHubBackToNormalWaitsForTheAnswerToAPendingSearch() throws Exception {
      Model hub = stageHubSearch(productBuilder().zigbee().build());

      // the old window closes just after a new search was sent
      search();
      SendAndExpect request = popRequest();
      assertStartPairingRequestSent(hub.getAddress(), request);
      hubState(hub, HubCapability.STATE_NORMAL);
      assertSearchingHubNotFound(productAddress);
      assertNoHubRequestsSent();

      // and the hub opens a new one for it
      hubState(hub, HubCapability.STATE_PAIRING);
      request.getAction().onResponse(context, buildStartPairingResponse(hub.getAddress()));
      assertSearchingHubNotFound(productAddress);
      assertNoHubRequestsSent();
   }

   @Test
   public void testHubBackToNormalIsAppliedWhenThePendingSearchIsRefused() throws Exception {
      Model hub = stageHubSearch(productBuilder().zigbee().build());

      search();
      SendAndExpect request = popRequest();
      hubState(hub, HubCapability.STATE_NORMAL);
      assertSearchingHubNotFound(productAddress);

      // the hub's error reply comes to onResponse
      request.getAction().onResponse(context, errorFromHub(hub));

      assertIdle();
      assertEquals(ErrorEvent.MESSAGE_TYPE, responses.getValues().get(responses.getValues().size() - 1).getMessageType());
      // the search that was refused isn't sent again
      assertNoHubRequestsSent();
   }

   @Test
   public void testHubBackToNormalIsAppliedWhenThePendingSearchIsNeverAnswered() throws Exception {
      Model hub = stageHubSearch(productBuilder().zigbee().build());

      search();
      popRequest();
      hubState(hub, HubCapability.STATE_NORMAL);
      assertSearchingHubNotFound(productAddress);

      // no answer and no timeout: the pending change's own timer goes off
      pendingExpires();

      assertIdle();
      assertNoHubRequestsSent();
   }

   @Test
   public void testPendingSearchThatExpiresWhileTheHubPairsKeepsSearching() throws Exception {
      // expiring before the idle check, which an event at the same time would also run
      PairingUtils.config().setRequestTimeoutMs(TimeUnit.SECONDS.toMillis(5));
      Model hub = stageHubSearch(productBuilder().zigbee().build());

      search();
      popRequest();
      pendingExpires();

      assertSearchingHubNotFound(productAddress);
      assertFalse(PairingUtils.getHubPairingInfo(context).isPresent());
      assertEquals(HubCapability.STATE_PAIRING, context.models().getModelByAddress(hub.getAddress()).getAttribute(HubCapability.ATTR_STATE));
   }

   @Test
   public void testPendingTimerIsClearedWithTheAnswer() throws Exception {
      Model hub = stageHubSearch(productBuilder().zigbee().build());

      search();
      SendAndExpect request = popRequest();
      assertTrue(SubsystemUtils.getTimeout(context, PairingUtils.VAR_PENDING_TIMEOUT).isPresent());
      request.getAction().onResponse(context, buildStartPairingResponse(hub.getAddress()));

      assertFalse(SubsystemUtils.getTimeout(context, PairingUtils.VAR_PENDING_TIMEOUT).isPresent());
   }

   @Test
   public void testOlderSearchFailingDoesNotStopTheNewerOneBeingRenewed() throws Exception {
      Model hub = stageSearchFromTheSteps();

      // the first of two searches is refused after the second was sent
      search(productAddress, ImmutableMap.of());
      SendAndExpect first = popRequest();
      search(productAddress, ImmutableMap.of());
      SendAndExpect second = popRequest();
      first.getAction().onResponse(context, errorFromHub(hub));

      // its client is told, but the newer search isn't marked as failed
      assertEquals(ErrorEvent.MESSAGE_TYPE, responses.getValues().get(responses.getValues().size() - 1).getMessageType());
      assertFalse(PairingUtils.isHubPairingResent(context));
      assertTrue(PairingUtils.getHubPairingInfo(context).isPresent());

      second.getAction().onResponse(context, buildStartPairingResponse(hub.getAddress()));
      long remaining = remainingMs();

      // the hub kept its window's timer for both, so it is asked again for the rest of the newer one
      hubState(hub, HubCapability.STATE_NORMAL);

      assertSearchingHubNotFound(productAddress);
      assertNoRequests();
      assertStartForTheRest(hub, popRequest(), remaining);
   }

   //////////
   // S2 PIN waits
   //////////

   @Test
   public void testHubBackToNormalKeepsSearchingWhileADeviceWaitsForAPin() throws Exception {
      Model hub = stageHubSearch(productZWave());
      hubAsksForPin(hub);
      assertEquals("request-1", context.model().getS2PinRequestId());

      hubState(hub, HubCapability.STATE_NORMAL);

      assertEquals(PairingStateName.Searching.name(), context.getVariable("pairingState").as(String.class));
      assertEquals("request-1", context.model().getS2PinRequestId());
      assertNoHubRequestsSent();
   }

   @Test
   public void testHubThatLeftDuringAPinWaitIsAskedForTheRestWhenTheWaitEnds() throws Exception {
      Model hub = stageHubSearch(productZWave());
      hubAsksForPin(hub);
      hubState(hub, HubCapability.STATE_NORMAL);
      assertNoHubRequestsSent();
      long remaining = remainingMs();

      hubFinishesPin(hub, S2PinFinishedEvent.RESULT_GRANTED);

      assertEquals(PairingStateName.Searching.name(), context.getVariable("pairingState").as(String.class));
      assertNotContainsRequestMessageWithAttrs(PairingRequestRequest.NAME, ImmutableMap.of(PairingRequestRequest.ATTR_ACTIONTYPE, PairingRequestRequest.ACTIONTYPE_STOP_PAIRING));
      assertStartForTheRest(hub, popRequest(), remaining);
   }

   @Test
   public void testHubThatLeftDuringAPinWaitNearTheEndOfTheSearchEndsItWhenTheWaitEnds() throws Exception {
      Model hub = stageHubSearch(productZWave());
      hubAsksForPin(hub);
      hubState(hub, HubCapability.STATE_NORMAL);
      searchEndsIn(TimeUnit.SECONDS.toMillis(5));

      hubFinishesPin(hub, S2PinFinishedEvent.RESULT_FAILED);

      assertIdle();
      assertNoHubRequestsSent();
   }

   @Test
   public void testHubThatCameBackDuringAPinWaitIsStoppedAndAskedForTheRestWhenTheWaitEnds() throws Exception {
      Model hub = stageHubSearch(productZWave());
      hubAsksForPin(hub);
      hubState(hub, HubCapability.STATE_DOWN);
      hubState(hub, HubCapability.STATE_NORMAL);
      assertNoRequests();
      assertNoHubRequestsSent();
      long remaining = remainingMs();

      hubFinishesPin(hub, S2PinFinishedEvent.RESULT_TIMEOUT);

      assertEquals(PairingStateName.Searching.name(), context.getVariable("pairingState").as(String.class));
      assertStopPairingRequestSent(hub.getAddress());
      assertStartForTheRest(hub, popRequest(), remaining);
   }

   @Test
   public void testHubPairingWhenThePinWaitEndsIsLeftAlone() throws Exception {
      Model hub = stageHubSearch(productZWave());
      hubAsksForPin(hub);

      hubFinishesPin(hub, S2PinFinishedEvent.RESULT_GRANTED);

      assertEquals(PairingStateName.Searching.name(), context.getVariable("pairingState").as(String.class));
      assertNoHubRequestsSent();
   }

   @Test
   public void testHubThatRefusedASearchDuringAPinWaitIsNotAskedAgainWhenTheWaitEnds() throws Exception {
      Model hub = stageHubSearch(productZWave());
      hubAsksForPin(hub);
      search();
      SendAndExpect request = popRequest();
      hubState(hub, HubCapability.STATE_NORMAL);

      // the failure is held off by the wait, like the NORMAL before it
      request.getAction().onResponse(context, errorFromHub(hub));
      assertEquals(PairingStateName.Searching.name(), context.getVariable("pairingState").as(String.class));

      hubFinishesPin(hub, S2PinFinishedEvent.RESULT_GRANTED);

      assertIdle();
      assertNoHubRequestsSent();
   }

   //////////
   // The hub coming back online at NORMAL, which may not be its mode when HubRegistry marks it
   // online from a heartbeat after timing it out
   //////////

   @Test
   public void testHubComingBackOnlineIsStoppedAndAskedForTheRestOfTheSearch() throws Exception {
      Model hub = stageHubSearch(productBuilder().zigbee().build());

      // timed out and marked online from a heartbeat: the hub is still pairing on its old timer, but reported as NORMAL
      hubState(hub, HubCapability.STATE_DOWN);
      assertSearchingHubNotFound(productAddress);
      long remaining = remainingMs();
      hubState(hub, HubCapability.STATE_NORMAL);

      assertSearchingHubNotFound(productAddress);
      assertStopPairingRequestSent(hub.getAddress());
      SendAndExpect start = popRequest();
      assertStartForTheRest(hub, start, remaining);
      assertTrue(PairingUtils.isHubModeUnknown(context));

      start.getAction().onResponse(context, buildStartPairingResponse(hub.getAddress()));
      hubState(hub, HubCapability.STATE_PAIRING);
      assertSearchingHubNotFound(productAddress);
      assertFalse(PairingUtils.isHubModeUnknown(context));

      // and now its window ends with the search
      clearRequests();
      searchEndsIn(TimeUnit.SECONDS.toMillis(2));
      hubState(hub, HubCapability.STATE_NORMAL);
      assertIdle();
      assertNoRequests();
      assertNoHubRequestsSent();
   }

   @Test
   public void testHubComingBackOnlineNearTheEndOfTheSearchEndsItAndStopsTheHub() throws Exception {
      Model hub = stageHubSearch(productBuilder().zigbee().build());
      searchEndsIn(TimeUnit.SECONDS.toMillis(10));

      hubState(hub, HubCapability.STATE_DOWN);
      hubState(hub, HubCapability.STATE_NORMAL);

      assertIdle();
      assertStopPairingRequestSent(hub.getAddress());
      // no unpairing it may be in is the subsystem's
      assertNotContainsRequestMessageWithAttrs(UnpairingRequestRequest.NAME, ImmutableMap.of());
      assertNoHubRequestsSent();
      assertFalse(PairingUtils.isHubModeUnknown(context));
   }

   @Test
   public void testHubComingBackWhileASearchIsPendingIsAskedAgainOnceAnswered() throws Exception {
      Model hub = stageHubSearch(productBuilder().zigbee().build());
      search();
      SendAndExpect request = popRequest();

      hubState(hub, HubCapability.STATE_DOWN);
      hubState(hub, HubCapability.STATE_NORMAL);
      // the answer decides
      assertNoRequests();
      assertNoHubRequestsSent();

      // but a hub that was still pairing kept its old window for it
      request.getAction().onResponse(context, buildStartPairingResponse(hub.getAddress()));

      assertSearchingHubNotFound(productAddress);
      assertStopPairingRequestSent(hub.getAddress());
      assertStartPairingRequestSent(hub.getAddress(), popRequest());
   }

   @Test
   public void testHubComingBackWhileARenewalIsPendingIsAskedAgainOnceAnswered() throws Exception {
      Model hub = stageSearchFromTheSteps();
      hubState(hub, HubCapability.STATE_NORMAL);
      SendAndExpect renewal = popRequest();
      assertStartPairingRequestSent(hub.getAddress(), renewal);

      hubState(hub, HubCapability.STATE_DOWN);
      hubState(hub, HubCapability.STATE_NORMAL);
      // the answer decides
      assertNoRequests();
      assertNoHubRequestsSent();

      long remaining = remainingMs();
      renewal.getAction().onResponse(context, buildStartPairingResponse(hub.getAddress()));

      // the answer may be from before the connection dropped, so the hub is stopped and asked again
      assertSearchingHubNotFound(productAddress);
      assertStopPairingRequestSent(hub.getAddress());
      assertStartForTheRest(hub, popRequest(), remaining);
   }

   @Test
   public void testHubComingBackOnlineDuringTheStepsIsStoppedBeforeTheSearch() throws Exception {
      expectLoadProductAndReturn(productZigbee()).anyTimes();
      expectCurrentProductAndReturn(productZigbee()).anyTimes();
      replay();
      Model hub = stagePairingStepsHub();

      hubState(hub, HubCapability.STATE_DOWN);
      hubState(hub, HubCapability.STATE_NORMAL);
      assertPairingStepsHub(productAddress);
      assertNoRequests();

      search(productAddress, ImmutableMap.of());

      assertStopPairingRequestSent(hub.getAddress());
      assertStartPairingRequestSent(hub.getAddress(), popRequest());
   }

   @Test
   public void testHubComingBackOnlineDuringTheStepsIsStoppedWhenTheyEnd() throws Exception {
      expectLoadProductAndReturn(productZigbee()).anyTimes();
      expectCurrentProductAndReturn(productZigbee()).anyTimes();
      replay();
      Model hub = stagePairingStepsHub();
      hubState(hub, HubCapability.STATE_DOWN);
      hubState(hub, HubCapability.STATE_NORMAL);

      stopSearching();

      assertIdle();
      assertStopPairingRequestSent(hub.getAddress());
      assertNotContainsRequestMessageWithAttrs(UnpairingRequestRequest.NAME, ImmutableMap.of());
   }

   @Test
   public void testHubComingBackSoonAfterPairingEndedOfflineIsStopped() throws Exception {
      Model hub = stageHubSearch(productBuilder().zigbee().build());
      hubState(hub, HubCapability.STATE_DOWN);

      // it can't be told to stop while it is offline
      stopSearching();
      assertIdle();
      assertNoRequests();

      hubState(hub, HubCapability.STATE_NORMAL);

      assertIdle();
      assertStopPairingRequestSent(hub.getAddress());
      assertNotContainsRequestMessageWithAttrs(UnpairingRequestRequest.NAME, ImmutableMap.of());
      assertFalse(PairingUtils.isHubModeUnknown(context));
   }

   @Test
   public void testHubComingBackLongAfterPairingEndedIsLeftAlone() throws Exception {
      Model hub = addModel(ModelFixtures.buildHubAttributes().put(HubCapability.ATTR_STATE, HubCapability.STATE_DOWN).create());
      replay();
      start();
      context.model().setPairingModeChanged(new Date(System.currentTimeMillis() - PairingDuration.MAX_MS - 1));
      // a reset's window that ended while the hub was offline
      PairingUtils.setHubUnpairingOwned(context);

      hubState(hub, HubCapability.STATE_NORMAL);

      assertNoRequests();
      assertFalse(PairingUtils.isHubModeUnknown(context));
      assertFalse(PairingUtils.isHubUnpairingOwned(context));
   }

   //////////
   // The hub coming back online still pairing or unpairing, which it reports when it connects
   //////////

   @Test
   public void testHubComingBackPairingAfterStopSearchingWhileOfflineIsStopped() throws Exception {
      Model hub = stageHubSearch(productBuilder().zigbee().build());
      hubState(hub, HubCapability.STATE_DOWN);
      stopSearching();
      assertIdle();
      assertNoRequests();

      hubState(hub, HubCapability.STATE_PAIRING);

      assertIdle();
      assertStopPairingRequestSent(hub.getAddress());
      // its mode is known
      assertNotContainsRequestMessageWithAttrs(UnpairingRequestRequest.NAME, ImmutableMap.of());
      assertNoHubRequestsSent();
   }

   @Test
   public void testHubComingBackPairingAfterTheSearchTimedOutWhileOfflineIsStopped() throws Exception {
      Model hub = stageHubSearch(productBuilder().zigbee().build());
      hubState(hub, HubCapability.STATE_DOWN);
      // the idle check, then the end of the search
      sendTimeout();
      commit();
      sendTimeout();
      commit();
      assertIdle();
      assertNoRequests();

      hubState(hub, HubCapability.STATE_PAIRING);

      assertIdle();
      assertStopPairingRequestSent(hub.getAddress());
      assertNotContainsRequestMessageWithAttrs(UnpairingRequestRequest.NAME, ImmutableMap.of());
   }

   @Test
   public void testHubComingBackPairingLongAfterPairingEndedIsStopped() throws Exception {
      Model hub = addModel(ModelFixtures.buildHubAttributes().put(HubCapability.ATTR_STATE, HubCapability.STATE_DOWN).create());
      replay();
      start();
      context.model().setPairingModeChanged(new Date(System.currentTimeMillis() - PairingDuration.MAX_MS - 1));

      // nothing open asked for it, so it is stopped whenever it comes back pairing
      hubState(hub, HubCapability.STATE_PAIRING);

      assertStopPairingRequestSent(hub.getAddress());
      assertNotContainsRequestMessageWithAttrs(UnpairingRequestRequest.NAME, ImmutableMap.of());
   }

   @Test
   public void testHubComingBackUnpairingAfterTheResetStepsEndedWhileOfflineIsStopped() throws Exception {
      Model hub = stageZWaveResetSteps();
      hubState(hub, HubCapability.STATE_DOWN);
      sendTimeout();
      commit();
      assertIdle();
      assertNoRequests();

      hubState(hub, HubCapability.STATE_UNPAIRING);

      assertIdle();
      assertStopUnpairingRequestSent(hub.getAddress());
      assertNotContainsRequestMessageWithAttrs(PairingRequestRequest.NAME, ImmutableMap.of());
   }

   @Test
   public void testHubComingBackPairingWhileASearchFromIdleIsPendingIsLeftToItsAnswer() throws Exception {
      Model hub = stageSearchFromIdle();

      // the connection drops, and the hub comes back pairing, maybe for this search
      hubState(hub, HubCapability.STATE_DOWN);
      hubState(hub, HubCapability.STATE_PAIRING);
      assertIdlePendingSearching();
      assertNoRequests();

      popRequest().getAction().onResponse(context, buildStartPairingResponse(hub.getAddress()));

      assertSearchingHubNotFound(productAddress);
      assertNoRequests();
      assertNoHubRequestsSent();
   }

   @Test
   public void testHubComingBackPairingWhileASearchFromIdleIsPendingIsStoppedWhenItIsNeverAnswered() throws Exception {
      Model hub = stageSearchFromIdle();
      popRequest();
      hubState(hub, HubCapability.STATE_DOWN);
      hubState(hub, HubCapability.STATE_PAIRING);
      assertNoRequests();

      pendingExpires();

      assertIdle();
      assertStopPairingRequestSent(hub.getAddress());
      assertNotContainsRequestMessageWithAttrs(UnpairingRequestRequest.NAME, ImmutableMap.of());
   }

   @Test
   public void testHubMarkedOnlineWhileASearchFromIdleIsPendingIsLeftToItsAnswer() throws Exception {
      Model hub = stageSearchFromIdle();
      SendAndExpect request = popRequest();

      // HubRegistry's heartbeat path: NORMAL, in a mode the hub hasn't reported
      hubState(hub, HubCapability.STATE_DOWN);
      hubState(hub, HubCapability.STATE_NORMAL);
      // not stopped, which would undo the search if the hub got it
      assertIdlePendingSearching();
      assertNoRequests();
      assertTrue(PairingUtils.isHubModeUnknown(context));

      request.getAction().onResponse(context, buildStartPairingResponse(hub.getAddress()));

      // it may have kept an older window, so it is stopped and asked for the rest
      assertSearchingHubNotFound(productAddress);
      assertStopPairingRequestSent(hub.getAddress());
      assertStartPairingRequestSent(hub.getAddress(), popRequest());
   }

   @Test
   public void testHubMarkedOnlineWhileASearchFromIdleIsPendingIsStoppedWhenItIsRefused() throws Exception {
      Model hub = stageSearchFromIdle();
      SendAndExpect request = popRequest();
      hubState(hub, HubCapability.STATE_DOWN);
      hubState(hub, HubCapability.STATE_NORMAL);
      assertNoRequests();

      request.getAction().onResponse(context, errorFromHub(hub));

      assertIdle();
      assertStopPairingRequestSent(hub.getAddress());
      assertNotContainsRequestMessageWithAttrs(UnpairingRequestRequest.NAME, ImmutableMap.of());
      assertFalse(PairingUtils.isHubModeUnknown(context));
   }

   @Test
   public void testHubComingBackPairingDuringASearchIsFollowed() throws Exception {
      Model hub = stageSearchFromTheSteps();

      hubState(hub, HubCapability.STATE_DOWN);
      hubState(hub, HubCapability.STATE_PAIRING);

      // it reported its mode, so there is nothing to put right
      assertSearchingHubNotFound(productAddress);
      assertNoRequests();
      assertNoHubRequestsSent();

      // and its window closing before the search's is followed as before
      long remaining = remainingMs();
      hubState(hub, HubCapability.STATE_NORMAL);
      assertSearchingHubNotFound(productAddress);
      assertNoRequests();
      assertStartForTheRest(hub, popRequest(), remaining);
   }

   @Test
   public void testHubComingBackPairingNearTheEndOfTheSearchIsStoppedWhenItEnds() throws Exception {
      Model hub = stageHubSearch(productBuilder().zigbee().build());
      searchEndsIn(TimeUnit.SECONDS.toMillis(10));
      hubState(hub, HubCapability.STATE_DOWN);
      hubState(hub, HubCapability.STATE_PAIRING);
      assertSearchingHubNotFound(productAddress);
      assertNoRequests();

      // the idle check, then the end of the search
      sendTimeout();
      commit();
      sendTimeout();
      commit();

      assertIdle();
      assertStopPairingRequestSent(hub.getAddress());
      assertNotContainsRequestMessageWithAttrs(UnpairingRequestRequest.NAME, ImmutableMap.of());
      assertNoHubRequestsSent();
   }

   @Test
   public void testHubComingBackUnpairingDuringASearchIsAskedToPairForTheRest() throws Exception {
      Model hub = stageHubSearch(productZWave());
      // in the subsystem's own unpairing window: a FactoryReset whose answer was lost, say
      PairingUtils.setHubUnpairingOwned(context);
      hubState(hub, HubCapability.STATE_DOWN);
      long remaining = remainingMs();

      hubState(hub, HubCapability.STATE_UNPAIRING);

      assertSearchingHubNotFound(productAddress);
      assertStopUnpairingRequestSent(hub.getAddress());
      assertNotContainsRequestMessageWithAttrs(PairingRequestRequest.NAME, ImmutableMap.of(PairingRequestRequest.ATTR_ACTIONTYPE, PairingRequestRequest.ACTIONTYPE_STOP_PAIRING));
      SendAndExpect start = popRequest();
      assertStartForTheRest(hub, start, remaining);

      // the stop takes it through NORMAL on the way
      clearRequests();
      hubState(hub, HubCapability.STATE_NORMAL);
      start.getAction().onResponse(context, buildStartPairingResponse(hub.getAddress()));
      hubState(hub, HubCapability.STATE_PAIRING);
      assertSearchingHubNotFound(productAddress);
      assertNoRequests();
      assertNoHubRequestsSent();
   }

   @Test
   public void testHubComingBackUnpairingNearTheEndOfTheSearchEndsItAndStopsTheHub() throws Exception {
      Model hub = stageHubSearch(productZWave());
      PairingUtils.setHubUnpairingOwned(context);
      searchEndsIn(TimeUnit.SECONDS.toMillis(10));

      hubState(hub, HubCapability.STATE_DOWN);
      hubState(hub, HubCapability.STATE_UNPAIRING);

      assertIdle();
      assertStopUnpairingRequestSent(hub.getAddress());
      assertNotContainsRequestMessageWithAttrs(PairingRequestRequest.NAME, ImmutableMap.of());
      assertNoHubRequestsSent();
   }

   @Test
   public void testHubComingBackUnpairingWhileAFactoryResetIsPendingIsLeftToItsAnswer() throws Exception {
      Model hub = stageHubSearch(productZWave());
      factoryReset();
      assertStartUnpairingRequestSent(hub.getAddress(), popRequest());
      clearRequests();

      // the answer is lost with the connection, and the hub comes back unpairing for it
      hubState(hub, HubCapability.STATE_DOWN);
      hubState(hub, HubCapability.STATE_UNPAIRING);
      assertSearchingHubNotFound(productAddress);
      assertNoRequests();
      assertNoHubRequestsSent();

      // when it never comes, nobody was told the reset started, so the search ends and the hub is stopped
      pendingExpires();

      assertIdle();
      assertStopUnpairingRequestSent(hub.getAddress());
      assertNotContainsRequestMessageWithAttrs(PairingRequestRequest.NAME, ImmutableMap.of());
      assertNoHubRequestsSent();
   }

   @Test
   public void testHubComingBackUnpairingDuringAPinWaitIsAskedToPairForTheRestWhenTheWaitEnds() throws Exception {
      Model hub = stageHubSearch(productZWave());
      PairingUtils.setHubUnpairingOwned(context);
      hubAsksForPin(hub);
      hubState(hub, HubCapability.STATE_DOWN);
      hubState(hub, HubCapability.STATE_UNPAIRING);
      assertNoRequests();
      assertNoHubRequestsSent();
      long remaining = remainingMs();

      hubFinishesPin(hub, S2PinFinishedEvent.RESULT_GRANTED);

      assertEquals(PairingStateName.Searching.name(), context.getVariable("pairingState").as(String.class));
      assertStopUnpairingRequestSent(hub.getAddress());
      assertStartForTheRest(hub, popRequest(), remaining);
   }

   @Test
   public void testHubComingBackPairingOrUnpairingLeavesAMockSearchAlone() throws Exception {
      Model hub = stageHubSearch(productZWave());
      PairingUtils.setMockPairing(context);
      commit();

      hubState(hub, HubCapability.STATE_DOWN);
      hubState(hub, HubCapability.STATE_UNPAIRING);
      hubState(hub, HubCapability.STATE_DOWN);
      hubState(hub, HubCapability.STATE_PAIRING);

      assertSearchingHubNotFound(productAddress);
      assertNoRequests();
      assertNoHubRequestsSent();
   }

   @Test
   public void testHubComingBackUnpairingDuringTheStepsIsStoppedByTheSearch() throws Exception {
      expectLoadProductAndReturn(productZigbee()).anyTimes();
      expectCurrentProductAndReturn(productZigbee()).anyTimes();
      replay();
      Model hub = stagePairingStepsHub();

      hubState(hub, HubCapability.STATE_DOWN);
      hubState(hub, HubCapability.STATE_UNPAIRING);
      // the steps are left to their own timer
      assertPairingStepsHub(productAddress);
      assertNoRequests();
      assertNoHubRequestsSent();

      search(productAddress, ImmutableMap.of());

      assertStopUnpairingRequestSent(hub.getAddress());
      assertStartPairingRequestSent(hub.getAddress(), popRequest());
   }

   @Test
   public void testHubComingBackUnpairingDuringTheResetStepsIsLeftAlone() throws Exception {
      Model hub = stageZWaveResetSteps();

      // the window the reset asked for
      hubState(hub, HubCapability.STATE_DOWN);
      hubState(hub, HubCapability.STATE_UNPAIRING);

      assertFactoryResetZWave(productAddress);
      assertNoRequests();
      assertNoHubRequestsSent();
   }

   //////////
   // Timers
   //////////

   @Test
   public void testSearchTimerMatchesTheHubsWindow() throws Exception {
      Model hub = addModel(ModelFixtures.createHubAttributes());
      expectLoadProductAndReturn(productBuilder().zigbee().withPairingTimeoutMs(TEN_DAYS_MS).build()).anyTimes();
      replay();
      start();

      search(productAddress, ImmutableMap.of());
      SendAndExpect request = popRequest();
      long hubWindow = PairingRequestRequest.getTimeout(request.getMessage());
      long before = System.currentTimeMillis();
      request.getAction().onResponse(context, buildStartPairingResponse(hub.getAddress()));
      long after = System.currentTimeMillis();

      assertEquals(PairingDuration.MAX_MS, hubWindow);
      assertSearchingHubNotFound(productAddress);
      assertBetween(before + hubWindow, after + hubWindow, context.model().getSearchTimeout());
   }

   @Test
   public void testPairingStepsTimerMatchesTheHubsWindow() throws Exception {
      Model hub = addModel(ModelFixtures.createHubAttributes());
      expectLoadProductAndReturn(productBuilder().zigbee().withPairingTimeoutMs(-1).build()).anyTimes();
      replay();
      start();

      startPairing();
      SendAndExpect request = popRequest();
      long hubWindow = PairingRequestRequest.getTimeout(request.getMessage());
      long before = System.currentTimeMillis();
      request.getAction().onResponse(context, buildStartPairingResponse(hub.getAddress()));
      long after = System.currentTimeMillis();

      assertEquals(PairingDuration.MIN_MS, hubWindow);
      assertPairingStepsHub(productAddress);
      assertBetween(before + hubWindow, after + hubWindow, context.model().getSearchTimeout());
   }

   //////////
   // A factory reset the hub never answered
   //////////

   @Test
   public void testUnansweredFactoryResetDoesNotTakeOverTheHubComingBack() throws Exception {
      Model hub = stageHubSearch(productZWave());
      factoryReset();
      assertStartUnpairingRequestSent(hub.getAddress(), popRequest());

      // the reply is lost with the connection, and the hub comes back
      hubState(hub, HubCapability.STATE_DOWN);
      hubState(hub, HubCapability.STATE_NORMAL);

      // still waiting for the answer, but not taken for it
      assertSearchingHubNotFound(productAddress);
      assertEquals(PairingSubsystemCapability.PAIRINGMODE_HUB, context.model().getPairingMode());
      assertNoHubRequestsSent();

      // when it never comes, the hub may be unpairing or pairing, so both are stopped
      clearRequests();
      pendingExpires();
      assertIdle();
      assertStopPairingRequestSent(hub.getAddress());
      assertStopUnpairingRequestSent(hub.getAddress());
      assertNoHubRequestsSent();
   }

   @Test
   public void testExpiredFactoryResetDoesNotTakeOverTheHubComingBack() throws Exception {
      // a request that expires as soon as it is sent, as one does once its time is up and its
      // timeout was lost
      PairingUtils.config().setRequestTimeoutMs(0);
      Model hub = stageHubSearch(productBuilder().zwave().withPairingTimeoutMs(FIVE_MINUTES_MS).build());
      factoryReset();
      assertStartUnpairingRequestSent(hub.getAddress(), popRequest());
      assertFalse(PairingUtils.getHubPairingInfo(context).isPresent());

      hubState(hub, HubCapability.STATE_DOWN);
      hubState(hub, HubCapability.STATE_NORMAL);

      // the search goes on, with the hub put back into pairing mode for it
      assertSearchingHubNotFound(productAddress);
      assertEquals(PairingSubsystemCapability.PAIRINGMODE_HUB, context.model().getPairingMode());
      assertStartPairingRequestSent(hub.getAddress(), popRequest());
   }

   //////////
   // Unpairing windows someone else opened: removing a device (dev:Remove) asks the hub to unpair,
   // and so can a client such as Oculus
   //////////

   @Test
   public void testHubUnpairingForADeviceRemovalIsNotStoppedWhenItComesBack() throws Exception {
      Model hub = addModel(ModelFixtures.createHubAttributes());
      replay();
      start();

      // the removal asks the hub to unpair while the subsystem is Idle
      hubState(hub, HubCapability.STATE_UNPAIRING);
      assertFalse(PairingUtils.isHubUnpairingOwned(context));
      assertNoRequests();

      // a blip, or a hub-bridge restart, during the removal
      hubState(hub, HubCapability.STATE_DOWN);
      hubState(hub, HubCapability.STATE_UNPAIRING);

      // stopping it would make the removal fail; the hub's own timer ends it
      assertPairingState(PairingStateName.Idle);
      assertNoRequests();
      assertNoHubRequestsSent();
   }

   @Test
   public void testHubUnpairingForADeviceRemovalAfterTheResetStepsIsNotStoppedWhenItComesBack() throws Exception {
      Model hub = stageHubSearch(productZWave());
      factoryReset();
      SendAndExpect request = popRequest();
      assertStartUnpairingRequestSent(hub.getAddress(), request);
      // the reset's own window
      hubState(hub, HubCapability.STATE_UNPAIRING);
      request.getAction().onResponse(context, buildStartUnpairingResponse(hub.getAddress()));
      assertFactoryResetZWave(productAddress);
      assertTrue(PairingUtils.isHubUnpairingOwned(context));

      // the reset steps end and stop it
      sendTimeout();
      commit();
      assertIdle();
      assertStopUnpairingRequestSent(hub.getAddress());
      popRequest();
      hubState(hub, HubCapability.STATE_NORMAL);

      // then a device is removed, and the hub drops during the removal
      hubState(hub, HubCapability.STATE_UNPAIRING);
      clearRequests();
      hubState(hub, HubCapability.STATE_DOWN);
      hubState(hub, HubCapability.STATE_UNPAIRING);

      assertIdle();
      assertNoRequests();
      assertNoHubRequestsSent();
   }

   @Test
   public void testFactoryResetDuringADeviceRemovalTakesOverTheWindow() throws Exception {
      Model hub = stageHubSearch(productZWave());
      // a device removal cuts off the search's window
      hubState(hub, HubCapability.STATE_UNPAIRING);
      assertFalse(PairingUtils.isHubUnpairingOwned(context));
      assertSearchingHubNotFound(productAddress);

      // the hub, already unpairing, keeps that window for the reset, and the reset steps are shown in it
      factoryReset();
      SendAndExpect request = popRequest();
      assertStartUnpairingRequestSent(hub.getAddress(), request);
      request.getAction().onResponse(context, buildStartUnpairingResponse(hub.getAddress()));
      assertFactoryResetZWave(productAddress);
      assertTrue(PairingUtils.isHubUnpairingOwned(context));

      // so a hub that comes back in it after the steps ended offline is stopped, as for any reset
      hubState(hub, HubCapability.STATE_DOWN);
      sendTimeout();
      commit();
      assertIdle();
      clearRequests();
      hubState(hub, HubCapability.STATE_UNPAIRING);

      assertStopUnpairingRequestSent(hub.getAddress());
   }

   @Test
   public void testFactoryResetRefusedDuringADeviceRemovalLeavesItTheirs() throws Exception {
      Model hub = stageHubSearch(productZWave());
      hubState(hub, HubCapability.STATE_UNPAIRING);
      factoryReset();
      SendAndExpect request = popRequest();

      request.getAction().onResponse(context, errorFromHub(hub));

      assertFalse(PairingUtils.isHubUnpairingOwned(context));
      // nor does the refusal end the search, as the hub is still in the removal's window
      assertSearchingHubNotFound(productAddress);
      clearRequests();
      hubState(hub, HubCapability.STATE_DOWN);
      hubState(hub, HubCapability.STATE_UNPAIRING);
      assertSearchingHubNotFound(productAddress);
      assertNoRequests();
      assertNoHubRequestsSent();
   }

   @Test
   public void testHubUnpairingForADeviceRemovalDuringASearchIsLeftToEnd() throws Exception {
      Model hub = stageHubSearch(productZWave());
      // a device removal cuts off the search's window, as before
      hubState(hub, HubCapability.STATE_UNPAIRING);

      hubState(hub, HubCapability.STATE_DOWN);
      hubState(hub, HubCapability.STATE_UNPAIRING);

      // not stopped and restarted for the search
      assertSearchingHubNotFound(productAddress);
      assertNoRequests();
      assertNoHubRequestsSent();

      // when the removal ends the hub is asked for the rest of the search
      long remaining = remainingMs();
      hubState(hub, HubCapability.STATE_NORMAL);
      assertSearchingHubNotFound(productAddress);
      assertNoRequests();
      assertStartForTheRest(hub, popRequest(), remaining);
   }

   @Test
   public void testSearchEndingDuringADeviceRemovalLeavesItAlone() throws Exception {
      Model hub = stageHubSearch(productZWave());
      hubState(hub, HubCapability.STATE_UNPAIRING);

      stopSearching();

      // going to Idle stopped it before
      assertIdle();
      assertNoRequests();
      assertNoHubRequestsSent();
   }

   @Test
   public void testResetStepsEndingDuringADeviceRemovalLeaveItAlone() throws Exception {
      expectLoadProductAndReturn(productZigbee()).anyTimes();
      expectCurrentProductAndReturn(productZigbee()).anyTimes();
      replay();
      // a ZigBee device's reset steps, which don't unpair the hub
      Model hub = stageFactoryResetHub();
      hubState(hub, HubCapability.STATE_UNPAIRING);

      sendTimeout();
      commit();

      assertIdle();
      assertNoRequests();
      assertNoHubRequestsSent();
   }

   @Test
   public void testHubMarkedOnlineAfterADeviceRemovalIsOnlyStoppedPairing() throws Exception {
      Model hub = stageHubSearch(productZWave());
      hubState(hub, HubCapability.STATE_UNPAIRING);
      hubState(hub, HubCapability.STATE_DOWN);
      stopSearching();
      assertIdle();
      assertNoRequests();

      // HubRegistry's heartbeat path: the mode is unknown, but no unpairing since was the subsystem's
      hubState(hub, HubCapability.STATE_NORMAL);

      assertStopPairingRequestSent(hub.getAddress());
      assertNotContainsRequestMessageWithAttrs(UnpairingRequestRequest.NAME, ImmutableMap.of());
   }

   @Test
   public void testHubMarkedOnlineAfterTheResetStepsEndedWhileOfflineIsStoppedUnpairingToo() throws Exception {
      Model hub = stageZWaveResetSteps();
      hubState(hub, HubCapability.STATE_DOWN);
      sendTimeout();
      commit();
      assertIdle();
      assertNoRequests();

      // HubRegistry's heartbeat path: the mode is unknown, and its unpairing may still be the reset's
      hubState(hub, HubCapability.STATE_NORMAL);

      assertStopPairingRequestSent(hub.getAddress());
      assertStopUnpairingRequestSent(hub.getAddress());
      assertFalse(PairingUtils.isHubUnpairingOwned(context));
   }

   @Test
   public void testHubComingBackInAnUnpairingWindowNotSeenToStartIsLeftAlone() throws Exception {
      Model hub = addModel(ModelFixtures.buildHubAttributes().put(HubCapability.ATTR_STATE, HubCapability.STATE_DOWN).create());
      replay();
      start();

      // a device removal that started while hub:state showed DOWN, so the subsystem never saw it start
      hubState(hub, HubCapability.STATE_UNPAIRING);

      // no FactoryReset asked for it, so it isn't the subsystem's to stop
      assertPairingState(PairingStateName.Idle);
      assertNoRequests();
      assertNoHubRequestsSent();
   }

   @Test
   public void testDeviceRemovalDuringAMockResetIsNotStoppedWhenTheStepsEnd() throws Exception {
      Model hub = addModel(ModelFixtures.createHubAttributes());
      expectLoadProductAndReturn(productZWave()).anyTimes();
      expectCurrentProductAndReturn(productZWave()).anyTimes();
      replay();
      start();
      PairingUtils.setMockPairing(context);
      commit();
      startPairing();
      // a mock Z-Wave reset shows its steps in HUB_UNPAIRING mode without asking the hub to unpair
      factoryReset();
      assertFactoryResetZWave(productAddress);
      assertNoHubRequestsSent();

      hubState(hub, HubCapability.STATE_UNPAIRING);
      sendTimeout();
      commit();

      // it was taken for the reset's own window and stopped before
      assertIdle();
      assertNoRequests();
      assertNoHubRequestsSent();
   }

   @Test
   public void testFactoryResetPendingDuringADeviceRemovalDoesNotStopItWhenTheSearchEnds() throws Exception {
      Model hub = stageHubSearch(productZWave());
      hubState(hub, HubCapability.STATE_UNPAIRING);
      // the hub, already unpairing, would keep the removal's window for this
      factoryReset();
      assertStartUnpairingRequestSent(hub.getAddress(), popRequest());
      assertNoRequests();

      stopSearching();

      // a STOP_UNPAIRING for the reset still on its way would end the removal
      assertIdle();
      assertNoRequests();
      assertNoHubRequestsSent();
   }

   @Test
   public void testDeviceRemovalAfterTheResetsWindowClosedIsNotStoppedWhenTheStepsEnd() throws Exception {
      Model hub = stageHubSearch(productZWave());
      factoryReset();
      SendAndExpect request = popRequest();
      // stopping pairing to start unpairing takes the hub through NORMAL, which doesn't end the reset's window
      hubState(hub, HubCapability.STATE_NORMAL);
      assertTrue(PairingUtils.isHubUnpairingOwned(context));
      hubState(hub, HubCapability.STATE_UNPAIRING);
      request.getAction().onResponse(context, buildStartUnpairingResponse(hub.getAddress()));
      assertFactoryResetZWave(productAddress);

      // the reset's window closes before the steps end, and a device removal starts
      hubState(hub, HubCapability.STATE_NORMAL);
      assertFalse(PairingUtils.isHubUnpairingOwned(context));
      hubState(hub, HubCapability.STATE_UNPAIRING);
      clearRequests();
      sendTimeout();
      commit();

      assertIdle();
      assertNoRequests();
      assertNoHubRequestsSent();
   }

   @Test
   public void testHubPairingEndsTheResetsWindow() throws Exception {
      Model hub = stageZWaveResetSteps();
      assertTrue(PairingUtils.isHubUnpairingOwned(context));

      // a client asks the hub straight to pair, which ends its unpairing; PAIRING to NORMAL wouldn't end it
      hubState(hub, HubCapability.STATE_PAIRING);

      assertFalse(PairingUtils.isHubUnpairingOwned(context));
   }

   //////////
   // A failed request that may still reach the hub
   //////////

   @Test
   public void testSearchFromIdleThatIsNeverAnsweredIsStopped() throws Exception {
      Model hub = stageSearchFromIdle();
      popRequest();

      pendingExpires();

      // the hub is at NORMAL, but the START_PAIRING may still reach it
      assertIdle();
      assertStopPairingRequestSent(hub.getAddress());
      assertNotContainsRequestMessageWithAttrs(UnpairingRequestRequest.NAME, ImmutableMap.of());
   }

   @Test
   public void testRenewalThatIsNeverAnsweredEndsTheSearchAndIsStopped() throws Exception {
      Model hub = stageSearchFromTheSteps();
      hubState(hub, HubCapability.STATE_NORMAL);
      popRequest();

      pendingExpires();

      assertIdle();
      assertEquals(1, requestsSent(PairingRequestRequest.NAME, PairingRequestRequest.ACTIONTYPE_STOP_PAIRING));
      assertNotContainsRequestMessageWithAttrs(UnpairingRequestRequest.NAME, ImmutableMap.of());
      assertNoHubRequestsSent();
   }

   @Test
   public void testSearchNeverAnsweredAfterTheHubCameBackIsStoppedOnce() throws Exception {
      Model hub = stageHubSearch(productBuilder().zigbee().build());
      search();
      popRequest();
      hubState(hub, HubCapability.STATE_DOWN);
      hubState(hub, HubCapability.STATE_NORMAL);
      assertNoRequests();

      pendingExpires();

      // Idle stops pairing for the unknown mode, which covers the request too, and no unpairing is the subsystem's
      assertIdle();
      assertEquals(1, requestsSent(PairingRequestRequest.NAME, PairingRequestRequest.ACTIONTYPE_STOP_PAIRING));
      assertEquals(0, requestsSent(UnpairingRequestRequest.NAME, UnpairingRequestRequest.ACTIONTYPE_STOP_UNPAIRING));
   }

   @Test
   public void testSearchNeverAnsweredDuringADeviceRemovalIsStopped() throws Exception {
      Model hub = stageHubSearch(productBuilder().zigbee().build());
      search();
      popRequest();
      // a device removal starts while the Search is on its way
      hubState(hub, HubCapability.STATE_UNPAIRING);

      pendingExpires();

      // the search waits for the removal to end, but the START_PAIRING may reach the hub after that
      assertPairingState(PairingStateName.Searching);
      assertStopPairingRequestSent(hub.getAddress());
      assertNotContainsRequestMessageWithAttrs(UnpairingRequestRequest.NAME, ImmutableMap.of());

      clearRequests();
      hubState(hub, HubCapability.STATE_NORMAL);
      assertIdle();
      assertNoRequests();
      assertNoHubRequestsSent();
   }

   //////////
   // The hub coming back again while a request sent after it came back is on its way
   //////////

   @Test
   public void testSecondReconnectWhileARenewalIsPendingIsLookedAtOnceAnswered() throws Exception {
      Model hub = stageHubSearch(productBuilder().zigbee().build());
      hubState(hub, HubCapability.STATE_DOWN);
      hubState(hub, HubCapability.STATE_NORMAL);
      // stopped and asked for the rest, with its mode unknown
      assertStopPairingRequestSent(hub.getAddress());
      SendAndExpect renewal = popRequest();
      assertTrue(PairingUtils.isHubModeUnknown(context));

      clearRequests();
      hubState(hub, HubCapability.STATE_DOWN);
      hubState(hub, HubCapability.STATE_NORMAL);
      assertNoRequests();
      assertNoHubRequestsSent();

      long remaining = remainingMs();
      renewal.getAction().onResponse(context, buildStartPairingResponse(hub.getAddress()));

      // the answer may be from before the second drop
      assertSearchingHubNotFound(productAddress);
      assertStopPairingRequestSent(hub.getAddress());
      assertStartForTheRest(hub, popRequest(), remaining);
   }

   @Test
   public void testSecondReconnectWhileASearchFromTheStepsIsPendingIsLookedAtOnceAnswered() throws Exception {
      expectLoadProductAndReturn(productZigbee()).anyTimes();
      expectCurrentProductAndReturn(productZigbee()).anyTimes();
      replay();
      Model hub = stagePairingStepsHub();
      hubState(hub, HubCapability.STATE_DOWN);
      hubState(hub, HubCapability.STATE_NORMAL);
      search(productAddress, ImmutableMap.of());
      assertStopPairingRequestSent(hub.getAddress());
      SendAndExpect request = popRequest();

      clearRequests();
      hubState(hub, HubCapability.STATE_DOWN);
      hubState(hub, HubCapability.STATE_NORMAL);
      assertNoRequests();

      request.getAction().onResponse(context, buildStartPairingResponse(hub.getAddress()));

      assertSearchingHubNotFound(productAddress);
      assertStopPairingRequestSent(hub.getAddress());
      assertStartPairingRequestSent(hub.getAddress(), popRequest());
   }

   @Test
   public void testHubReconnectsAreCountedOnlyWhileARequestIsPending() throws Exception {
      Model hub = stageHubSearch(productBuilder().zigbee().build());

      // handled when it comes, so not counted, which would save the subsystem for nothing
      hubState(hub, HubCapability.STATE_DOWN);
      hubState(hub, HubCapability.STATE_PAIRING);
      assertEquals(0, PairingUtils.hubReconnects(context));

      // left to the answer of the request on its way
      search();
      hubState(hub, HubCapability.STATE_DOWN);
      hubState(hub, HubCapability.STATE_PAIRING);
      assertEquals(1, PairingUtils.hubReconnects(context));
   }

   //////////
   // An older request's answer arriving after a newer request was sent
   //////////

   @Test
   public void testOlderSearchAnsweredDoesNotHideTheNewerOnesRefusal() throws Exception {
      Model hub = stageSearchFromTheSteps();
      search(productAddress, ImmutableMap.of());
      SendAndExpect first = popRequest();
      search(productAddress, ImmutableMap.of());
      SendAndExpect second = popRequest();

      first.getAction().onResponse(context, buildStartPairingResponse(hub.getAddress()));
      // the newer one's answer is still to come
      assertTrue(PairingUtils.getHubPairingInfo(context).isPresent());

      second.getAction().onResponse(context, errorFromHub(hub));
      assertEquals(ErrorEvent.MESSAGE_TYPE, responses.getValues().get(responses.getValues().size() - 1).getMessageType());
      assertTrue(PairingUtils.isHubPairingResent(context));

      // so the hub isn't asked again when its window closes
      hubState(hub, HubCapability.STATE_NORMAL);
      assertIdle();
      assertNoHubRequestsSent();
   }

   @Test
   public void testOlderStartPairingAnsweredFromIdleLeavesItToTheNewerSearch() throws Exception {
      Model hub = addModel(ModelFixtures.createHubAttributes());
      expectLoadProductAndReturn(productZigbee()).anyTimes();
      expectCurrentProductAndReturn(productZigbee()).anyTimes();
      replay();
      start();
      startPairing();
      SendAndExpect first = popRequest();
      search(productAddress, ImmutableMap.of());
      SendAndExpect second = popRequest();

      first.getAction().onResponse(context, buildStartPairingResponse(hub.getAddress()));
      hubState(hub, HubCapability.STATE_PAIRING);
      assertIdlePendingSearching();

      second.getAction().onResponse(context, errorFromHub(hub));

      // as for any refused request from Idle, the hub is stopped
      assertIdle();
      assertStopPairingRequestSent(hub.getAddress());
   }

   @Test
   public void testFactoryResetAnsweredAfterTheSearchEndedLeavesIdleAlone() throws Exception {
      Model hub = stageHubSearch(productZWave());
      factoryReset();
      SendAndExpect request = popRequest();
      stopSearching();
      assertIdle();

      request.getAction().onResponse(context, buildStartUnpairingResponse(hub.getAddress()));

      // HUB_UNPAIRING was set before the answer was checked, so Idle went on showing it
      assertIdle();
      assertFalse(PairingUtils.isHubUnpairingOwned(context));
   }

   //////////
   // Helpers
   //////////

   private Model stageHubSearch(ProductCatalogEntry product) throws Exception {
      expectLoadProductAndReturn(product).anyTimes();
      expectCurrentProductAndReturn(product).anyTimes();
      replay();
      Model hub = stageSearchingHub();
      assertSearchingHubNotFound(productAddress);
      return hub;
   }

   /** A Search sent from Idle, waiting for its answer. */
   private Model stageSearchFromIdle() throws Exception {
      Model hub = addModel(ModelFixtures.createHubAttributes());
      expectLoadProductAndReturn(productBuilder().zigbee().build()).anyTimes();
      expectCurrentProductAndReturn(productBuilder().zigbee().build()).anyTimes();
      replay();
      start();
      search(productAddress, ImmutableMap.of());
      assertIdlePendingSearching();
      assertStartPairingRequestSent(hub.getAddress(), sendAndExpectOperations.get(0));
      assertNoRequests();
      return hub;
   }

   private Model stageZWaveResetSteps() throws Exception {
      expectLoadProductAndReturn(productZWave()).anyTimes();
      expectCurrentProductAndReturn(productZWave()).anyTimes();
      replay();
      Model hub = stageFactoryResetZWave();
      assertFactoryResetZWave(productAddress);
      assertNoRequests();
      return hub;
   }

   /** StartPairing put the hub in pairing mode, and Search went on from the steps screens. */
   private Model stageSearchFromTheSteps() throws Exception {
      ProductCatalogEntry product = productBuilder().zigbee().withPairingTimeoutMs(FIVE_MINUTES_MS).build();
      expectLoadProductAndReturn(product).anyTimes();
      expectCurrentProductAndReturn(product).anyTimes();
      replay();
      Model hub = stagePairingStepsHub();

      sendPairingRequest(SearchRequest.builder().withProductAddress(productAddress).withS2PinEntry(true).build());
      SendAndExpect request = popRequest();
      assertStartPairingRequestSent(hub.getAddress(), request);
      request.getAction().onResponse(context, buildStartPairingResponse(hub.getAddress()));
      assertSearchingHubNotFound(productAddress);
      assertNoRequests();
      return hub;
   }

   /** As stageSearchFromTheSteps, after the hub was asked again for the rest of the search. */
   private Model stageRenewedSearch() throws Exception {
      Model hub = stageSearchFromTheSteps();
      hubState(hub, HubCapability.STATE_NORMAL);
      SendAndExpect renewal = popRequest();
      renewal.getAction().onResponse(context, buildStartPairingResponse(hub.getAddress()));
      hubState(hub, HubCapability.STATE_PAIRING);
      assertSearchingHubNotFound(productAddress);
      assertNoHubRequestsSent();
      return hub;
   }

   private void hubState(Model hub, String state) {
      updateModel(hub.getAddress(), ImmutableMap.of(HubCapability.ATTR_STATE, state));
      commit();
   }

   private void searchEndsIn(long ms) {
      context.model().setSearchTimeout(new Date(System.currentTimeMillis() + ms));
      commit();
   }

   private long remainingMs() {
      return context.model().getSearchTimeout().getTime() - System.currentTimeMillis();
   }

   private void pendingExpires() {
      subsystem.onEvent(timeout(PairingUtils.VAR_PENDING_TIMEOUT), context);
      commit();
   }

   private PlatformMessage errorFromHub(Model hub) {
      return
         PlatformMessage
            .builder()
            .from(hub.getAddress())
            .to(context.model().getAddress())
            .withPayload(Errors.fromCode("hub.pairing.failed", "the radios didn't start"))
            .create();
   }

   private void assertStartForTheRest(Model hub, SendAndExpect start, long remainingBefore) {
      assertStartPairingRequestSent(hub.getAddress(), start);
      long timeout = PairingRequestRequest.getTimeout(start.getMessage());
      assertTrue("timeout " + timeout + " past the " + remainingBefore + " ms left", timeout <= remainingBefore);
      assertTrue("timeout " + timeout + " well short of the " + remainingBefore + " ms left", timeout > remainingBefore - TimeUnit.SECONDS.toMillis(5));
   }

   private void hubAsksForPin(Model hub) {
      MessageBody body =
         S2PinRequiredEvent
            .builder()
            .withRequestId("request-1")
            .withNode(12)
            .withDsk("00000-11111-22222-33333-44444-55555-11111-22222")
            .withTimeoutMs(200000L)
            .build();
      fromHub(hub, body);
   }

   private void hubFinishesPin(Model hub, String result) {
      fromHub(hub, S2PinFinishedEvent.builder().withRequestId("request-1").withNode(12).withResult(result).build());
   }

   private void fromHub(Model hub, MessageBody body) {
      PlatformMessage message =
         PlatformMessage
            .builder()
            .from(Address.hubService(hub.getId(), "zwave"))
            .to(context.model().getAddress())
            .withPlaceId(placeId.toString())
            .withTimestamp(new Date())
            .withPayload(body)
            .create();
      subsystem.onEvent(new MessageReceivedEvent(message), context);
      commit();
   }

   /** How many requests of this type and action were sent without expecting an answer, as the stops are. */
   private int requestsSent(String type, String actionType) {
      int count = 0;
      for(MessageBody body: requests.getValues()) {
         if(type.equals(body.getMessageType()) && actionType.equals(body.getAttributes().get(PairingRequestRequest.ATTR_ACTIONTYPE))) {
            count++;
         }
      }
      return count;
   }

   private static void assertBetween(long from, long to, Date actual) {
      assertTrue(actual + " before " + new Date(from), actual.getTime() >= from);
      assertTrue(actual + " after " + new Date(to), actual.getTime() <= to);
   }
}
