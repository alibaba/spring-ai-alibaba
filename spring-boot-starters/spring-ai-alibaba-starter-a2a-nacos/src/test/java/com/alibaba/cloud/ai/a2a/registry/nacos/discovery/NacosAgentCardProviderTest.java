/*
 * Copyright 2024-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.alibaba.cloud.ai.a2a.registry.nacos.discovery;

import java.lang.management.ManagementFactory;
import java.lang.management.ThreadInfo;
import java.lang.management.ThreadMXBean;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import com.alibaba.cloud.ai.graph.agent.a2a.AgentCardWrapper;
import com.alibaba.nacos.api.ai.A2aService;
import com.alibaba.nacos.api.ai.listener.AbstractNacosAgentCardListener;
import com.alibaba.nacos.api.ai.listener.NacosAgentCardEvent;
import com.alibaba.nacos.api.ai.model.a2a.AgentCapabilities;
import com.alibaba.nacos.api.ai.model.a2a.AgentCardDetailInfo;
import com.alibaba.nacos.api.exception.NacosException;
import com.alibaba.nacos.api.exception.runtime.NacosRuntimeException;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class NacosAgentCardProviderTest {

	@Test
	void shouldKeepMultipleAgentCardsIsolatedOnNacosUpdates() throws Exception {
		A2aService a2aService = mock(A2aService.class);
		when(a2aService.getAgentCard("A")).thenReturn(createNacosCard("A", "http://host-a:8080/a2a"));
		when(a2aService.getAgentCard("B")).thenReturn(createNacosCard("B", "http://host-b:8080/a2a"));

		NacosAgentCardProvider provider = new NacosAgentCardProvider(a2aService);

		AgentCardWrapper cardA = provider.getAgentCard("A");
		AgentCardWrapper cardB = provider.getAgentCard("B");

		ArgumentCaptor<AbstractNacosAgentCardListener> listenerACaptor = ArgumentCaptor
			.forClass(AbstractNacosAgentCardListener.class);
		ArgumentCaptor<AbstractNacosAgentCardListener> listenerBCaptor = ArgumentCaptor
			.forClass(AbstractNacosAgentCardListener.class);
		verify(a2aService).subscribeAgentCard(eq("A"), listenerACaptor.capture());
		verify(a2aService).subscribeAgentCard(eq("B"), listenerBCaptor.capture());

		NacosAgentCardEvent updateA = mock(NacosAgentCardEvent.class);
		when(updateA.getAgentCard()).thenReturn(createNacosCard("A", "http://host-a-updated:8080/a2a"));
		listenerACaptor.getValue().onEvent(updateA);

		assertThat(cardA.name()).isEqualTo("A");
		assertThat(cardA.url()).isEqualTo("http://host-a-updated:8080/a2a");
		assertThat(cardB.name()).isEqualTo("B");
		assertThat(cardB.url()).isEqualTo("http://host-b:8080/a2a");

		NacosAgentCardEvent updateB = mock(NacosAgentCardEvent.class);
		when(updateB.getAgentCard()).thenReturn(createNacosCard("B", "http://host-b-updated:8080/a2a"));
		listenerBCaptor.getValue().onEvent(updateB);

		assertThat(cardA.name()).isEqualTo("A");
		assertThat(cardA.url()).isEqualTo("http://host-a-updated:8080/a2a");
		assertThat(cardB.name()).isEqualTo("B");
		assertThat(cardB.url()).isEqualTo("http://host-b-updated:8080/a2a");
	}

	@Test
	void shouldCacheAgentCardAndSubscribeOnlyOncePerName() throws Exception {
		A2aService a2aService = mock(A2aService.class);
		when(a2aService.getAgentCard("A")).thenReturn(createNacosCard("A", "http://host-a:8080/a2a"));

		NacosAgentCardProvider provider = new NacosAgentCardProvider(a2aService);

		AgentCardWrapper first = provider.getAgentCard("A");
		AgentCardWrapper second = provider.getAgentCard("A");

		assertThat(second).isSameAs(first);
		// Nacos is consulted on every lookup, the subscription is made only once.
		verify(a2aService, times(2)).getAgentCard("A");
		verify(a2aService, times(1)).subscribeAgentCard(eq("A"), any(AbstractNacosAgentCardListener.class));
	}

	@Test
	void shouldStopReturningRemovedCardAndDiscoverReRegistrationOnSingleSubscription() throws Exception {
		A2aService a2aService = mock(A2aService.class);
		when(a2aService.getAgentCard("A")).thenReturn(createNacosCard("A", "http://host-a:8080/a2a"));

		NacosAgentCardProvider provider = new NacosAgentCardProvider(a2aService);

		AgentCardWrapper beforeRemoval = provider.getAgentCard("A");
		assertThat(beforeRemoval.url()).isEqualTo("http://host-a:8080/a2a");

		ArgumentCaptor<AbstractNacosAgentCardListener> listenerCaptor = ArgumentCaptor
			.forClass(AbstractNacosAgentCardListener.class);
		verify(a2aService).subscribeAgentCard(eq("A"), listenerCaptor.capture());

		// The card is removed: a notification without a card arrives and Nacos no
		// longer finds the name.
		NacosAgentCardEvent removal = mock(NacosAgentCardEvent.class);
		when(removal.getAgentCard()).thenReturn(null);
		listenerCaptor.getValue().onEvent(removal);
		doThrow(new NacosException(NacosException.NOT_FOUND, "agent card A not found")).when(a2aService)
			.getAgentCard("A");

		assertThatThrownBy(() -> provider.getAgentCard("A")).isInstanceOfSatisfying(NacosRuntimeException.class,
				e -> assertThat(e.getErrCode()).isEqualTo(NacosException.NOT_FOUND));

		// The same name is registered again at another endpoint.
		doReturn(createNacosCard("A", "http://host-a-moved:9090/a2a")).when(a2aService).getAgentCard("A");

		AgentCardWrapper afterReRegistration = provider.getAgentCard("A");
		assertThat(afterReRegistration.url()).isEqualTo("http://host-a-moved:9090/a2a");
		assertThat(afterReRegistration).isSameAs(beforeRemoval);

		verify(a2aService, times(1)).subscribeAgentCard(eq("A"), any(AbstractNacosAgentCardListener.class));
		verify(a2aService, never()).unsubscribeAgentCard(eq("A"), any(AbstractNacosAgentCardListener.class));
	}

	@Test
	void shouldFollowRemovalAndReRegistrationWhenNoNotificationArrives() throws Exception {
		A2aService a2aService = mock(A2aService.class);
		when(a2aService.getAgentCard("A")).thenReturn(createNacosCard("A", "http://host-a:8080/a2a"));

		NacosAgentCardProvider provider = new NacosAgentCardProvider(a2aService);

		AgentCardWrapper held = provider.getAgentCard("A");

		doThrow(new NacosException(NacosException.NOT_FOUND, "agent card A not found")).when(a2aService)
			.getAgentCard("A");

		assertThatThrownBy(() -> provider.getAgentCard("A")).isInstanceOfSatisfying(NacosRuntimeException.class,
				e -> assertThat(e.getErrCode()).isEqualTo(NacosException.NOT_FOUND));

		doReturn(createNacosCard("A", "http://host-a-moved:9090/a2a")).when(a2aService).getAgentCard("A");

		assertThat(provider.getAgentCard("A").url()).isEqualTo("http://host-a-moved:9090/a2a");
		// A wrapper handed out before the removal follows the card as well.
		assertThat(held.url()).isEqualTo("http://host-a-moved:9090/a2a");

		verify(a2aService, times(1)).subscribeAgentCard(eq("A"), any(AbstractNacosAgentCardListener.class));
		verify(a2aService, never()).unsubscribeAgentCard(eq("A"), any(AbstractNacosAgentCardListener.class));
	}

	@Test
	void shouldReturnCurrentEndpointWhenRefreshNotificationIsMissed() throws Exception {
		A2aService a2aService = mock(A2aService.class);
		when(a2aService.getAgentCard("A")).thenReturn(createNacosCard("A", "http://host-a:8080/a2a"));

		NacosAgentCardProvider provider = new NacosAgentCardProvider(a2aService);

		provider.getAgentCard("A");

		// The endpoint changes in Nacos, but the listener is never notified.
		doReturn(createNacosCard("A", "http://host-a-moved:9090/a2a")).when(a2aService).getAgentCard("A");

		assertThat(provider.getAgentCard("A").url()).isEqualTo("http://host-a-moved:9090/a2a");
		verify(a2aService, times(1)).subscribeAgentCard(eq("A"), any(AbstractNacosAgentCardListener.class));
	}

	@Test
	void shouldReportMissingCardFromNacosAsNotFoundAndKeepHeldWrapperUsable() throws Exception {
		A2aService a2aService = mock(A2aService.class);
		when(a2aService.getAgentCard("A")).thenReturn(createNacosCard("A", "http://host-a:8080/a2a"));

		NacosAgentCardProvider provider = new NacosAgentCardProvider(a2aService);

		AgentCardWrapper held = provider.getAgentCard("A");

		doReturn(null).when(a2aService).getAgentCard("A");

		assertThatThrownBy(() -> provider.getAgentCard("A")).isInstanceOfSatisfying(NacosRuntimeException.class,
				e -> assertThat(e.getErrCode()).isEqualTo(NacosException.NOT_FOUND));
		assertThat(held.url()).isEqualTo("http://host-a:8080/a2a");
	}

	@Test
	void shouldKeepCardPushedWhileLookupIsQueryingNacos() throws Exception {
		A2aService a2aService = mock(A2aService.class);
		when(a2aService.getAgentCard("A")).thenReturn(createNacosCard("A", "http://host-a:8080/a2a"));

		NacosAgentCardProvider provider = new NacosAgentCardProvider(a2aService);

		provider.getAgentCard("A");

		ArgumentCaptor<AbstractNacosAgentCardListener> listenerCaptor = ArgumentCaptor
			.forClass(AbstractNacosAgentCardListener.class);
		verify(a2aService).subscribeAgentCard(eq("A"), listenerCaptor.capture());

		// Nacos pushes a newer card while the query of the lookup, which was answered
		// with the previous card, is still in flight.
		NacosAgentCardEvent pushed = mock(NacosAgentCardEvent.class);
		when(pushed.getAgentCard()).thenReturn(createNacosCard("A", "http://host-a-pushed:8080/a2a"));
		AgentCardDetailInfo previous = createNacosCard("A", "http://host-a:8080/a2a");
		doAnswer(invocation -> {
			listenerCaptor.getValue().onEvent(pushed);
			return previous;
		}).when(a2aService).getAgentCard("A");

		assertThat(provider.getAgentCard("A").url()).isEqualTo("http://host-a-pushed:8080/a2a");
	}

	@Test
	void shouldReturnQueriedCardWhenOlderCardIsPushedDuringQuery() throws Exception {
		A2aService a2aService = mock(A2aService.class);
		when(a2aService.getAgentCard("A")).thenReturn(createNacosCard("A", "http://host-a:8080/a2a"));

		NacosAgentCardProvider provider = new NacosAgentCardProvider(a2aService);
		AgentCardWrapper held = provider.getAgentCard("A");
		AbstractNacosAgentCardListener listener = subscribedListener(a2aService);

		// A poll saw the card at B, then the card moved to C. The event for B arrives
		// while a query that Nacos answers with C is in flight.
		NacosAgentCardEvent older = mock(NacosAgentCardEvent.class);
		when(older.getAgentCard()).thenReturn(createNacosCard("A", "http://host-b:8080/a2a"));
		AtomicInteger queries = new AtomicInteger();
		doAnswer(invocation -> {
			if (queries.incrementAndGet() == 1) {
				listener.onEvent(older);
			}
			return createNacosCard("A", "http://host-c:8080/a2a");
		}).when(a2aService).getAgentCard("A");

		assertThat(provider.getAgentCard("A").url()).isEqualTo("http://host-c:8080/a2a");
		assertThat(held.url()).isEqualTo("http://host-c:8080/a2a");
		assertThat(queries).hasValue(2);
	}

	@Test
	void shouldKeepPushedCardWhenQueryAfterThePushConfirmsIt() throws Exception {
		A2aService a2aService = mock(A2aService.class);
		when(a2aService.getAgentCard("A")).thenReturn(createNacosCard("A", "http://host-a:8080/a2a"));

		NacosAgentCardProvider provider = new NacosAgentCardProvider(a2aService);
		AgentCardWrapper held = provider.getAgentCard("A");
		AbstractNacosAgentCardListener listener = subscribedListener(a2aService);

		// Nacos answers the query with A, then the card moves to C and the push of C
		// arrives before that answer does. The next query finds C registered.
		NacosAgentCardEvent newer = mock(NacosAgentCardEvent.class);
		when(newer.getAgentCard()).thenReturn(createNacosCard("A", "http://host-c:8080/a2a"));
		AtomicReference<String> registeredUrl = new AtomicReference<>("http://host-a:8080/a2a");
		AtomicInteger queries = new AtomicInteger();
		doAnswer(invocation -> {
			AgentCardDetailInfo answer = createNacosCard("A", registeredUrl.get());
			if (queries.incrementAndGet() == 1) {
				registeredUrl.set("http://host-c:8080/a2a");
				listener.onEvent(newer);
			}
			return answer;
		}).when(a2aService).getAgentCard("A");

		assertThat(provider.getAgentCard("A").url()).isEqualTo("http://host-c:8080/a2a");
		assertThat(held.url()).isEqualTo("http://host-c:8080/a2a");
		assertThat(queries).hasValue(2);
	}

	@Test
	void shouldStopQueryingWhenListenerReplacesCardDuringEveryQuery() throws Exception {
		A2aService a2aService = mock(A2aService.class);
		when(a2aService.getAgentCard("A")).thenReturn(createNacosCard("A", "http://host-a:8080/a2a"));

		NacosAgentCardProvider provider = new NacosAgentCardProvider(a2aService);
		AgentCardWrapper held = provider.getAgentCard("A");
		AbstractNacosAgentCardListener listener = subscribedListener(a2aService);

		// Every query is overtaken by a push of yet another card.
		AtomicInteger queries = new AtomicInteger();
		NacosAgentCardEvent pushed = mock(NacosAgentCardEvent.class);
		when(pushed.getAgentCard())
			.thenAnswer(invocation -> createNacosCard("A", "http://host-a-pushed-" + queries.get() + ":8080/a2a"));
		doAnswer(invocation -> {
			if (queries.incrementAndGet() > 10) {
				throw new IllegalStateException("The lookup keeps querying Nacos");
			}
			listener.onEvent(pushed);
			return createNacosCard("A", "http://host-a-moved:9090/a2a");
		}).when(a2aService).getAgentCard("A");

		// The lookup gives up after three queries and keeps the card pushed last.
		assertThat(provider.getAgentCard("A")).isSameAs(held);
		assertThat(held.url()).isEqualTo("http://host-a-pushed-3:8080/a2a");
		assertThat(queries).hasValue(3);
	}

	@Test
	void shouldApplyNewerAnswerWhenLookupsOfSameNameOverlap() throws Exception {
		A2aService a2aService = mock(A2aService.class);
		AtomicReference<String> registeredUrl = new AtomicReference<>("http://host-a:8080/a2a");
		AtomicInteger queries = new AtomicInteger();
		CountDownLatch firstRefreshAnswered = new CountDownLatch(1);
		CountDownLatch deliverFirstRefreshAnswer = new CountDownLatch(1);
		CountDownLatch secondRefreshAnswered = new CountDownLatch(1);
		CountDownLatch firstLookupDone = new CountDownLatch(1);
		when(a2aService.getAgentCard("A")).thenAnswer(invocation -> {
			// Nacos answers with the card that is registered at this moment.
			AgentCardDetailInfo answer = createNacosCard("A", registeredUrl.get());
			int query = queries.incrementAndGet();
			if (query == 2) {
				// The answer to the first refresh is delayed on its way back.
				firstRefreshAnswered.countDown();
				await(deliverFirstRefreshAnswer);
			}
			else if (query == 3) {
				// The answer to the second refresh arrives after the first lookup ended.
				secondRefreshAnswered.countDown();
				await(firstLookupDone);
			}
			return answer;
		});

		NacosAgentCardProvider provider = new NacosAgentCardProvider(a2aService);
		AgentCardWrapper held = provider.getAgentCard("A");

		AtomicReference<Object> firstOutcome = new AtomicReference<>();
		Thread first = start(() -> {
			try {
				return provider.getAgentCard("A");
			}
			finally {
				firstLookupDone.countDown();
			}
		}, firstOutcome);
		await(firstRefreshAnswered);

		// The card moves after Nacos answered the first refresh.
		registeredUrl.set("http://host-a-moved:9090/a2a");
		AtomicReference<Object> secondOutcome = new AtomicReference<>();
		Thread second = start(() -> provider.getAgentCard("A").url(), secondOutcome);
		awaitQueryAnsweredOrBlockedBy(secondRefreshAnswered, second, first);

		deliverFirstRefreshAnswer.countDown();
		join(first);
		join(second);

		assertThat(firstOutcome.get()).isSameAs(held);
		assertThat(secondOutcome.get()).isEqualTo("http://host-a-moved:9090/a2a");
		assertThat(held.url()).isEqualTo("http://host-a-moved:9090/a2a");
		assertThat(queries).hasValue(3);
	}

	@Test
	void shouldQueryNacosForLookupThatWaitedWhileAnotherCreatedTheWrapper() throws Exception {
		A2aService a2aService = mock(A2aService.class);
		AtomicReference<String> registeredUrl = new AtomicReference<>("http://host-a:8080/a2a");
		AtomicInteger queries = new AtomicInteger();
		CountDownLatch secondQueried = new CountDownLatch(1);
		when(a2aService.getAgentCard("A")).thenAnswer(invocation -> {
			if (queries.incrementAndGet() == 2) {
				secondQueried.countDown();
			}
			return createNacosCard("A", registeredUrl.get());
		});
		CountDownLatch subscribing = new CountDownLatch(1);
		CountDownLatch finishSubscription = new CountDownLatch(1);
		doAnswer(invocation -> {
			subscribing.countDown();
			await(finishSubscription);
			return null;
		}).when(a2aService).subscribeAgentCard(eq("A"), any(AbstractNacosAgentCardListener.class));

		NacosAgentCardProvider provider = new NacosAgentCardProvider(a2aService);

		AtomicReference<Object> firstOutcome = new AtomicReference<>();
		Thread first = start(() -> provider.getAgentCard("A"), firstOutcome);
		await(subscribing);

		// The card moves after Nacos answered the first lookup, which is still
		// subscribing when the second lookup of the same name starts.
		registeredUrl.set("http://host-a-moved:9090/a2a");
		AtomicReference<Object> secondOutcome = new AtomicReference<>();
		Thread second = start(() -> provider.getAgentCard("A").url(), secondOutcome);
		awaitQueryAnsweredOrBlockedBy(secondQueried, second, first);

		finishSubscription.countDown();
		join(first);
		join(second);

		assertThat(secondOutcome.get()).isEqualTo("http://host-a-moved:9090/a2a");
		assertThat(firstOutcome.get()).isInstanceOfSatisfying(AgentCardWrapper.class,
				wrapper -> assertThat(wrapper.url()).isEqualTo("http://host-a-moved:9090/a2a"));
		assertThat(queries).hasValue(2);
		verify(a2aService, times(1)).subscribeAgentCard(eq("A"), any(AbstractNacosAgentCardListener.class));
	}

	@Test
	void shouldNotMakeListenerWaitForLookupThatIsQueryingNacos() throws Exception {
		A2aService a2aService = mock(A2aService.class);
		when(a2aService.getAgentCard("A")).thenReturn(createNacosCard("A", "http://host-a:8080/a2a"));

		NacosAgentCardProvider provider = new NacosAgentCardProvider(a2aService);
		AgentCardWrapper held = provider.getAgentCard("A");

		ArgumentCaptor<AbstractNacosAgentCardListener> listenerCaptor = ArgumentCaptor
			.forClass(AbstractNacosAgentCardListener.class);
		verify(a2aService).subscribeAgentCard(eq("A"), listenerCaptor.capture());

		AtomicReference<String> registeredUrl = new AtomicReference<>("http://host-a:8080/a2a");
		CountDownLatch queryAnswered = new CountDownLatch(1);
		CountDownLatch deliverAnswer = new CountDownLatch(1);
		doAnswer(invocation -> {
			AgentCardDetailInfo answer = createNacosCard("A", registeredUrl.get());
			queryAnswered.countDown();
			await(deliverAnswer);
			return answer;
		}).when(a2aService).getAgentCard("A");

		NacosAgentCardEvent pushed = mock(NacosAgentCardEvent.class);
		when(pushed.getAgentCard()).thenReturn(createNacosCard("A", "http://host-a-pushed:8080/a2a"));

		AtomicReference<Object> lookupOutcome = new AtomicReference<>();
		Thread lookup = start(() -> provider.getAgentCard("A"), lookupOutcome);
		try {
			await(queryAnswered);

			// The card moves after Nacos answered the query, and Nacos pushes it from
			// its own thread while the answer is still in flight.
			registeredUrl.set("http://host-a-pushed:8080/a2a");
			Thread push = start(() -> {
				listenerCaptor.getValue().onEvent(pushed);
				return null;
			}, new AtomicReference<>());
			join(push);
			assertThat(held.url()).isEqualTo("http://host-a-pushed:8080/a2a");
		}
		finally {
			deliverAnswer.countDown();
		}
		join(lookup);

		assertThat(lookupOutcome.get()).isSameAs(held);
		assertThat(held.url()).isEqualTo("http://host-a-pushed:8080/a2a");
	}

	@Test
	void shouldNotMakeLookupOfAnotherNameWaitForLookupThatIsQueryingNacos() throws Exception {
		A2aService a2aService = mock(A2aService.class);
		when(a2aService.getAgentCard("A")).thenReturn(createNacosCard("A", "http://host-a:8080/a2a"));
		when(a2aService.getAgentCard("B")).thenReturn(createNacosCard("B", "http://host-b:8080/a2a"));

		NacosAgentCardProvider provider = new NacosAgentCardProvider(a2aService);
		AgentCardWrapper cardA = provider.getAgentCard("A");
		AgentCardWrapper cardB = provider.getAgentCard("B");

		CountDownLatch queryAnswered = new CountDownLatch(1);
		CountDownLatch deliverAnswer = new CountDownLatch(1);
		doAnswer(invocation -> {
			AgentCardDetailInfo moved = createNacosCard("A", "http://host-a-moved:9090/a2a");
			queryAnswered.countDown();
			await(deliverAnswer);
			return moved;
		}).when(a2aService).getAgentCard("A");
		doReturn(createNacosCard("B", "http://host-b-moved:9090/a2a")).when(a2aService).getAgentCard("B");

		AtomicReference<Object> outcomeA = new AtomicReference<>();
		Thread lookupA = start(() -> provider.getAgentCard("A"), outcomeA);
		try {
			await(queryAnswered);

			AtomicReference<Object> outcomeB = new AtomicReference<>();
			Thread lookupB = start(() -> provider.getAgentCard("B"), outcomeB);
			join(lookupB);
			assertThat(outcomeB.get()).isSameAs(cardB);
			assertThat(cardB.url()).isEqualTo("http://host-b-moved:9090/a2a");
			assertThat(cardA.url()).isEqualTo("http://host-a:8080/a2a");
		}
		finally {
			deliverAnswer.countDown();
		}
		join(lookupA);

		assertThat(outcomeA.get()).isSameAs(cardA);
		assertThat(cardA.url()).isEqualTo("http://host-a-moved:9090/a2a");
	}

	@Test
	void shouldRemoveListenerWhenSubscriptionFails() throws Exception {
		A2aService a2aService = mock(A2aService.class);
		when(a2aService.getAgentCard("A")).thenReturn(createNacosCard("A", "http://host-a:8080/a2a"));
		when(a2aService.subscribeAgentCard(eq("A"), any(AbstractNacosAgentCardListener.class)))
			.thenThrow(new NacosException(NacosException.SERVER_ERROR, "subscription timed out"))
			.thenThrow(new NacosException(NacosException.SERVER_ERROR, "subscription timed out"))
			.thenReturn(null);
		// Removing the listener of the first attempt fails too; the lookup still
		// reports the subscription failure.
		doThrow(new NacosException(NacosException.CLIENT_DISCONNECT, "not connected")).doNothing()
			.when(a2aService)
			.unsubscribeAgentCard(eq("A"), any(AbstractNacosAgentCardListener.class));

		NacosAgentCardProvider provider = new NacosAgentCardProvider(a2aService);

		for (int attempt = 0; attempt < 2; attempt++) {
			assertThatThrownBy(() -> provider.getAgentCard("A")).isInstanceOfSatisfying(NacosRuntimeException.class,
					e -> assertThat(e.getErrCode()).isEqualTo(NacosException.SERVER_ERROR));
		}
		AgentCardWrapper wrapper = provider.getAgentCard("A");

		ArgumentCaptor<AbstractNacosAgentCardListener> subscribed = ArgumentCaptor
			.forClass(AbstractNacosAgentCardListener.class);
		ArgumentCaptor<AbstractNacosAgentCardListener> unsubscribed = ArgumentCaptor
			.forClass(AbstractNacosAgentCardListener.class);
		verify(a2aService, times(3)).subscribeAgentCard(eq("A"), subscribed.capture());
		verify(a2aService, times(2)).unsubscribeAgentCard(eq("A"), unsubscribed.capture());
		// Exactly the listeners of the two failed attempts were removed.
		assertThat(unsubscribed.getAllValues()).hasSize(2);
		assertThat(unsubscribed.getAllValues().get(0)).isSameAs(subscribed.getAllValues().get(0));
		assertThat(unsubscribed.getAllValues().get(1)).isSameAs(subscribed.getAllValues().get(1));

		// The listener of the successful attempt stays and updates the wrapper.
		NacosAgentCardEvent pushed = mock(NacosAgentCardEvent.class);
		when(pushed.getAgentCard()).thenReturn(createNacosCard("A", "http://host-a-pushed:8080/a2a"));
		subscribed.getAllValues().get(2).onEvent(pushed);
		assertThat(wrapper.url()).isEqualTo("http://host-a-pushed:8080/a2a");
	}

	@Test
	void shouldThrowWhenGetAgentCardCalledWithoutPriorLookup() {
		A2aService a2aService = mock(A2aService.class);
		NacosAgentCardProvider provider = new NacosAgentCardProvider(a2aService);

		assertThatThrownBy(provider::getAgentCard).isInstanceOf(IllegalStateException.class);
	}

	private static AbstractNacosAgentCardListener subscribedListener(A2aService a2aService) throws NacosException {
		ArgumentCaptor<AbstractNacosAgentCardListener> listenerCaptor = ArgumentCaptor
			.forClass(AbstractNacosAgentCardListener.class);
		verify(a2aService).subscribeAgentCard(eq("A"), listenerCaptor.capture());
		return listenerCaptor.getValue();
	}

	private static Thread start(Callable<Object> task, AtomicReference<Object> outcome) {
		Thread thread = new Thread(() -> {
			try {
				outcome.set(task.call());
			}
			catch (Throwable t) {
				outcome.set(t);
			}
		});
		thread.setDaemon(true);
		thread.start();
		return thread;
	}

	private static void await(CountDownLatch latch) throws InterruptedException {
		if (!latch.await(10, TimeUnit.SECONDS)) {
			throw new IllegalStateException("The expected step was not reached");
		}
	}

	private static void join(Thread thread) throws InterruptedException {
		thread.join(TimeUnit.SECONDS.toMillis(10));
		assertThat(thread.isAlive()).as("thread is still running").isFalse();
	}

	/**
	 * Returns once the lookup has had its query answered or is blocked on a lock held by
	 * the other lookup, whichever the provider lets happen.
	 */
	private static void awaitQueryAnsweredOrBlockedBy(CountDownLatch queryAnswered, Thread lookup, Thread owner) {
		ThreadMXBean threads = ManagementFactory.getThreadMXBean();
		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
		while (queryAnswered.getCount() > 0 && lookup.isAlive()) {
			ThreadInfo info = threads.getThreadInfo(lookup.getId());
			if (info != null && info.getLockOwnerId() == owner.getId()) {
				return;
			}
			if (System.nanoTime() - deadline > 0) {
				throw new IllegalStateException("The lookup neither queried Nacos nor waited for the other lookup");
			}
			Thread.onSpinWait();
		}
	}

	private static AgentCardDetailInfo createNacosCard(String name, String url) {
		AgentCapabilities capabilities = new AgentCapabilities();
		capabilities.setStreaming(false);
		capabilities.setPushNotifications(false);
		capabilities.setStateTransitionHistory(false);

		AgentCardDetailInfo card = new AgentCardDetailInfo();
		card.setProtocolVersion("0.3.0");
		card.setName(name);
		card.setDescription("Description for " + name);
		card.setVersion("1.0.0");
		card.setUrl(url);
		card.setPreferredTransport("JSONRPC");
		card.setCapabilities(capabilities);
		card.setSkills(List.of());
		card.setDefaultInputModes(List.of("text/plain"));
		card.setDefaultOutputModes(List.of("text/plain"));
		return card;
	}

}
