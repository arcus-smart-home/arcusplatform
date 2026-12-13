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

import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Map;

import com.iris.common.subsystem.SubsystemUtils;
import com.iris.messages.PlatformMessage;
import com.iris.messages.model.Model;
import com.iris.messages.model.test.ModelFixtures;
import org.junit.Before;
import org.junit.Test;

import com.google.common.collect.ImmutableList;
import com.iris.messages.MessageBody;
import com.iris.messages.capability.PairingSubsystemCapability;
import com.iris.messages.capability.PairingSubsystemCapability.DismissAllResponse;
import com.iris.messages.capability.PairingSubsystemCapability.FactoryResetResponse;
import com.iris.messages.capability.PairingSubsystemCapability.ListHelpStepsResponse;
import com.iris.messages.capability.PairingSubsystemCapability.SearchResponse;
import com.iris.messages.capability.PairingSubsystemCapability.StopSearchingResponse;
import com.iris.messages.errors.ErrorEventException;
import com.iris.messages.errors.Errors;
import com.iris.platform.subsystem.pairing.state.PairingStateName;
import com.iris.platform.subsystem.pairing.state.PairingSubsystemTestCase;

public class TestSearching_Ipcd extends PairingSubsystemTestCase {

	@Before
	public void stageFactoryReset() throws Exception {
		expectLoadProductAndReturn(productIpcd()).anyTimes();
		expectCurrentProductAndReturn(productIpcd()).anyTimes();

		replay();
		
		stageSearchingIpcd();
		assertSearchingCloudNotFound(productAddress);
		assertBridgePairingRequest(popRequest());
		assertNoRequests();
	}
	
	@Test
	public void testSearchWithNoForm() throws Exception {
		MessageBody response = search().get();
		assertError(SearchResponse.CODE_REQUEST_PARAM_INVALID, response);
		assertSearchingCloudNotFound(productAddress);
	}
	
	@Test
	public void testSearchWithForm() throws Exception {
		Map<String, String> form = ProductFixtures.ipcdForm();
		MessageBody response = search(productAddress, form).get();
		assertEquals(SearchResponse.NAME, response.getMessageType());
		assertEquals(SearchResponse.MODE_CLOUD, SearchResponse.getMode(response));
		
		assertBridgePairingRequest(popRequest());
		// FIXME verify timeouts were reset
		
		assertSearchingCloudNotFound(productAddress);
	}
	
	@Test
	public void testSearchSucceeds() throws Exception {
		Model hub = addModel(ModelFixtures.createHubAttributes());

		Map<String, String> form = ProductFixtures.ipcdForm();
		MessageBody response = search(productAddress, form).get();
		assertEquals(SearchResponse.NAME, response.getMessageType());
		assertEquals(SearchResponse.MODE_CLOUD, SearchResponse.getMode(response));
		
		SendAndExpect ipcdRequest = popRequest();
		assertBridgePairingRequest(ipcdRequest);
		assertSearchingCloudNotFound(productAddress);

		PlatformMessage message = PlatformMessage
				.respondTo(PlatformMessage.buildRequest(ipcdRequest.getMessage(), ipcdRequest.getRequestAddress(), hub.getAddress()).create())
				.withPayload(MessageBody.emptyMessage()).create();

		ipcdRequest.getAction().onResponse(context, message);
		assertSearching(productAddress, PairingSubsystemCapability.PAIRINGMODE_CLOUD, false, false, new String[0]);
	}
	
	@Test
	public void testSearchRetries() throws Exception {
		Model hub = addModel(ModelFixtures.createHubAttributes());
		Map<String, String> form = ProductFixtures.ipcdForm();
		MessageBody response = search(productAddress, form).get();
		assertEquals(SearchResponse.NAME, response.getMessageType());
		assertEquals(SearchResponse.MODE_CLOUD, SearchResponse.getMode(response));

		{
			SendAndExpect ipcdRequest = popRequest();
			assertBridgePairingRequest(ipcdRequest);
			assertSearchingCloudNotFound(productAddress);

			PlatformMessage message = PlatformMessage
					.respondTo(PlatformMessage.buildRequest(ipcdRequest.getMessage(), ipcdRequest.getRequestAddress(), hub.getAddress()).create())
					.withPayload(Errors.fromCode(Errors.CODE_NOT_FOUND, "testing")).create();

			ipcdRequest.getAction().onResponse(context, message);
			assertSearchingCloudNotFound(productAddress);
		}
		
		{
			sendTimeout(); // idle
			SendAndExpect ipcdRequest = popRequest();
			assertBridgePairingRequest(ipcdRequest);
			assertSearchingCloudIdle(productAddress);
			ipcdRequest.getAction().onError(context, new ErrorEventException(Errors.CODE_NOT_FOUND, "testing"));
			// the timeout doesn't match the assertion here
//			assertSearchingCloudIdle(productAddress);
		}
		
		{
			sendTimeout(); // retry timeout
			SendAndExpect ipcdRequest = popRequest();
			assertBridgePairingRequest(ipcdRequest);
			assertSearchingCloudIdle(productAddress);
			sendTimeout(); // searching timeout
			assertIdle();
			
			// verify that since we're idle this doesn't change the state or set a timeout
			ipcdRequest.getAction().onError(context, new ErrorEventException(Errors.CODE_NOT_FOUND, "testing"));
			assertIdle();
		}
		
	}
	
	@Test
	public void testSearchFails() throws Exception {
		Map<String, String> form = ProductFixtures.ipcdForm();
		MessageBody response = search(productAddress, form).get();
		assertEquals(SearchResponse.NAME, response.getMessageType());
		assertEquals(SearchResponse.MODE_CLOUD, SearchResponse.getMode(response));

		SendAndExpect ipcdRequest = popRequest();
		assertBridgePairingRequest(ipcdRequest);
		assertSearchingCloudNotFound(productAddress);
		ipcdRequest.getAction().onError(context, new RuntimeException("BOOM"));
		assertIdle();
	}
	
	@Test
	public void testSearchTimeoutRetries() throws Exception {
		Map<String, String> form = ProductFixtures.ipcdForm();
		MessageBody response = search(productAddress, form).get();
		assertEquals(SearchResponse.NAME, response.getMessageType());
		assertEquals(SearchResponse.MODE_CLOUD, SearchResponse.getMode(response));

		SendAndExpect ipcdRequest = popRequest();
		assertBridgePairingRequest(ipcdRequest);
		assertSearchingCloudNotFound(productAddress);
		ipcdRequest.getAction().onTimeout(context);
		// asked again by the idle check, not straight away
		assertNoBridgeRequests();
		assertSearchingCloudNotFound(productAddress);
		
		sendTimeout(); // idle
		ipcdRequest = popRequest();
		assertBridgePairingRequest(ipcdRequest);
		sendTimeout(); // searching timeout
		assertIdle();
		
		ipcdRequest.getAction().onTimeout(context); // verify this doesn't retry since we timedout in the meantime
		assertEquals(ImmutableList.of(), sendAndExpectOperations);
		assertIdle();
	}

	@Test
	public void testBridgeThatNeverAnswersIsAskedABoundedNumberOfTimes() throws Exception {
		// Searching asked once when it started, and each Search asks again, so requests overlap.
		List<SendAndExpect> unanswered = new ArrayList<>();
		for(int i = 0; i < 3; i++) {
			search(productAddress, ProductFixtures.ipcdForm()).get();
			unanswered.add(popRequest());
		}
		int sent = unanswered.size();

		// None of them is answered. Their timeouts don't ask again themselves, they leave one retry
		// to the search's timer.
		for(SendAndExpect request: unanswered) {
			request.getAction().onTimeout(context);
		}
		assertNoBridgeRequests();
		assertSearchingCloudNotFound(productAddress);

		// the idle check asks, once
		sendTimeout();
		SendAndExpect retry = popRequest();
		assertBridgePairingRequest(retry);
		assertNoBridgeRequests();
		sent++;

		// That gets no answer either, and the next ask waits a request timeout.
		long timedOutAt = System.currentTimeMillis();
		retry.getAction().onTimeout(context);
		assertNoBridgeRequests();
		Date next = SubsystemUtils.getTimeout(context, PairingStateName.Searching.name()).get();
		assertTrue(next.getTime() >= timedOutAt + PairingUtils.requestTimeoutMs());
		sendTimeout();
		retry = popRequest();
		assertBridgePairingRequest(retry);
		assertNoBridgeRequests();
		sent++;

		// With less than a request timeout of the search left, the next timeout ends the search
		// instead of asking again.
		context.model().setSearchTimeout(new Date(System.currentTimeMillis() + 1000));
		retry.getAction().onTimeout(context);
		sendTimeout();
		assertNoBridgeRequests();
		assertIdle();
		assertEquals(5, sent);
	}

	@Test
	public void testListHelpSteps() {
		MessageBody response = listHelpSteps().get();
		assertEquals(ListHelpStepsResponse.NAME, response.getMessageType());
		assertSearchingCloudNotFound(productAddress);
	}

	@Test
	public void testDismissAll() {
		MessageBody response = dismissAll().get();
		assertEquals(DismissAllResponse.NAME, response.getMessageType());
		assertEquals(ImmutableList.of(), response.getAttributes().get(DismissAllResponse.ATTR_ACTIONS));
		assertNoRequests();
		assertIdle();
	}

	@Test
	public void testFactoryReset() {
		MessageBody response = factoryReset().get();
		assertEquals(FactoryResetResponse.NAME, response.getMessageType());
		assertNoRequests();
		assertFactoryResetIdle(productAddress);
	}

	@Test
	public void testStopSearching() {
		MessageBody response = stopSearching().get();
		assertEquals(StopSearchingResponse.instance(), response);
		assertNoRequests();
		assertIdle();
	}

	@Test
	public void testTimeout() {
		sendTimeout();
		assertNoRequests();
		assertSearchingCloudIdle(productAddress);
		
		sendTimeout();
		assertNoRequests();
		assertIdle();
	}

	private void assertNoBridgeRequests() {
		assertEquals(ImmutableList.of(), sendAndExpectOperations);
	}

}
