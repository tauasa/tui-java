package org.tauasa.mail;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import javax.mail.Address;
import javax.mail.Message;
import javax.mail.MessagingException;
import javax.mail.Provider;
import javax.mail.SendFailedException;
import javax.mail.Session;
import javax.mail.Transport;
import javax.mail.URLName;
import javax.mail.event.TransportEvent;
import javax.mail.event.TransportListener;
import javax.mail.internet.AddressException;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class AbstractMailServiceTest {

	/** What the fake transport saw, reset before each test */
	static final List<Address[]> sent = new CopyOnWriteArrayList<>();
	static final AtomicInteger listenersOnSendingTransport = new AtomicInteger();
	static final AtomicInteger inFlight = new AtomicInteger();
	static final AtomicInteger maxInFlight = new AtomicInteger();
	static final Set<String> sendingThreads = ConcurrentHashMap.newKeySet();
	static volatile CountDownLatch release;

	/** A transport that records each send instead of talking to a server */
	public static class FakeTransport extends Transport {
		private int listeners;

		public FakeTransport(Session session, URLName url) {
			super(session, url);
		}

		@Override
		protected boolean protocolConnect(String host, int port, String user, String password) {
			return true;
		}

		@Override
		public synchronized void addTransportListener(TransportListener l) {
			listeners++;
			super.addTransportListener(l);
		}

		@Override
		public void sendMessage(Message msg, Address[] to) throws MessagingException {
			sendingThreads.add(Thread.currentThread().getName());
			int now = inFlight.incrementAndGet();
			maxInFlight.accumulateAndGet(now, Math::max);
			try {
				CountDownLatch gate = release;
				if (gate != null) {
					gate.await(5, TimeUnit.SECONDS);
				}
				if ("true".equals(session.getProperty("fake.fail"))) {
					throw new SendFailedException("refused by the fake server");
				}
				listenersOnSendingTransport.addAndGet(listeners);
				sent.add(to);
				notifyTransportListeners(TransportEvent.MESSAGE_DELIVERED, to, new Address[0], new Address[0], msg);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				throw new MessagingException("interrupted", e);
			} finally {
				inFlight.decrementAndGet();
			}
		}
	}

	static class FakeMailService extends AbstractMailService {
		private final boolean fail;

		FakeMailService(boolean fail) {
			this.fail = fail;
		}

		@Override
		public Session createSession() {
			Properties props = new Properties();
			props.setProperty("fake.fail", String.valueOf(fail));
			Session session = Session.getInstance(props);
			session.addProvider(new Provider(Provider.Type.TRANSPORT, "fake", FakeTransport.class.getName(), "tests", "1"));
			session.setProtocolForAddress("rfc822", "fake");
			return session;
		}
	}

	private FakeMailService ok;
	private FakeMailService failing;

	@BeforeEach
	void reset() {
		sent.clear();
		listenersOnSendingTransport.set(0);
		inFlight.set(0);
		maxInFlight.set(0);
		sendingThreads.clear();
		release = null;
		ok = new FakeMailService(false);
		failing = new FakeMailService(true);
	}

	@AfterEach
	void close() {
		release = null;
		ok.close();
		failing.close();
	}

	private static EmailMessage email(String to) throws AddressException {
		return new EmailMessage(to, "from@example.com", "Hello", "Body");
	}

	@Test
	void sendMailDeliversOnTheCallingThreadThroughTheListenedTransport() throws Exception {
		ok.sendMail(email("a@example.com"));

		assertEquals(1, sent.size());
		assertEquals("a@example.com", sent.get(0)[0].toString());
		assertEquals(1, listenersOnSendingTransport.get(), "the result listener is on the transport that sent");
		assertEquals(Set.of(Thread.currentThread().getName()), sendingThreads);
	}

	@Test
	void sendMailWithATemplateSendsToTheGivenRecipients() throws Exception {
		ok.sendMail(List.of("a@example.com", "b@example.com"), email("ignored@example.com"));

		assertEquals(1, sent.size());
		assertEquals(2, sent.get(0).length);
		assertEquals("b@example.com", sent.get(0)[1].toString());
	}

	@Test
	void sendMailThrowsWhenSendingFails() {
		assertThrows(SendFailedException.class, () -> failing.sendMail(email("a@example.com")));
		assertThrows(SendFailedException.class,
				() -> failing.sendMail(List.of("a@example.com"), email("a@example.com")));
	}

	@Test
	void sendMailAsyncCompletesOnAPoolThread() throws Exception {
		ok.sendMailAsync(email("a@example.com")).get(5, TimeUnit.SECONDS);
		ok.sendMailAsync(List.of("b@example.com"), email("ignored@example.com")).get(5, TimeUnit.SECONDS);

		assertEquals(2, sent.size());
		assertEquals(2, listenersOnSendingTransport.get());
		assertTrue(sendingThreads.stream().allMatch(n -> n.startsWith("tui-mail-send-")), sendingThreads.toString());
		assertTrue(!sendingThreads.contains(Thread.currentThread().getName()));
	}

	@Test
	void sendMailAsyncReportsASendFailureThroughTheFuture() throws Exception {
		CompletableFuture<Void> f = failing.sendMailAsync(email("a@example.com"));

		ExecutionException e = assertThrows(ExecutionException.class, () -> f.get(5, TimeUnit.SECONDS));
		assertInstanceOf(SendFailedException.class, e.getCause());
	}

	@Test
	void sendMailAsyncThrowsABadAddressOnTheCallingThread() {
		assertThrows(AddressException.class,
				() -> ok.sendMailAsync(List.of("not an address"), email("a@example.com")));
		assertTrue(sent.isEmpty());
	}

	@Test
	void sendMailAsyncRunsAtMostAsyncThreadsAtOnce() throws Exception {
		release = new CountDownLatch(1);
		int count = AbstractMailService.ASYNC_THREADS * 3;
		CompletableFuture<?>[] all = new CompletableFuture<?>[count];
		for (int i = 0; i < count; i++) {
			all[i] = ok.sendMailAsync(email("a" + i + "@example.com"));
		}
		long deadline = System.currentTimeMillis() + 5000;
		while (inFlight.get() < AbstractMailService.ASYNC_THREADS && System.currentTimeMillis() < deadline) {
			Thread.sleep(10);
		}
		Thread.sleep(100);
		assertEquals(AbstractMailService.ASYNC_THREADS, inFlight.get());

		release.countDown();
		CompletableFuture.allOf(all).get(5, TimeUnit.SECONDS);
		assertEquals(count, sent.size());
		assertEquals(AbstractMailService.ASYNC_THREADS, maxInFlight.get());
		assertEquals(AbstractMailService.ASYNC_THREADS, sendingThreads.size());
	}

	@Test
	void closeLetsALaterAsyncSendStartNewThreads() throws Exception {
		ok.sendMailAsync(email("a@example.com")).get(5, TimeUnit.SECONDS);
		String first = sendingThreads.iterator().next();
		ok.close();
		sendingThreads.clear();

		ok.sendMailAsync(email("b@example.com")).get(5, TimeUnit.SECONDS);
		assertNotEquals(first, sendingThreads.iterator().next());
	}
}
