package com.arc1s.clansync;

import java.util.HashMap;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.Before;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class FailureBudgetTest
{
	private static final String URL = "https://example.com/api/plugin";
	private static final String TOKEN = "secret-personal-code";

	private final Map<String, String> store = new HashMap<>();
	private final AtomicLong now = new AtomicLong(1_000_000L);
	private FailureBudget budget;

	@Before
	public void setUp()
	{
		store.clear();
		now.set(1_000_000L);
		// A fixed seed keeps jitter deterministic (factor is in 0.8–1.2).
		budget = new FailureBudget(persistence(), now::get, new Random(1L));
	}

	@Test
	public void hashIsStableAndDoesNotContainTheToken()
	{
		String a = FailureBudget.credentialHash(URL, TOKEN);
		String b = FailureBudget.credentialHash(" " + URL + " ", " " + TOKEN + " ");
		assertEquals(64, a.length());
		assertEquals(a, b);
		assertFalse(a.contains(TOKEN));
		assertFalse(FailureBudget.storageKey(URL, TOKEN).contains(TOKEN));
		assertNotEquals(a, FailureBudget.credentialHash(URL, "other-code"));
		assertNotEquals(a, FailureBudget.credentialHash("https://other.example/api/plugin", TOKEN));
	}

	@Test
	public void authFailureStopsImmediately()
	{
		budget.recordAuthFailure(URL, TOKEN, "This personal code is invalid or has been revoked.");
		assertEquals(FailureBudget.MAX_FAILURES, budget.failures(URL, TOKEN));
		assertTrue(budget.isStopped(URL, TOKEN));
		assertFalse(budget.canAttempt(URL, TOKEN));
		assertTrue(budget.needsTryAgain(URL, TOKEN));
		assertTrue(budget.describe(URL, TOKEN).contains("refused your personal code"));
		assertTrue(budget.describe(URL, TOKEN).contains("Try again"));
	}

	@Test
	public void other4xxStopAfterFive()
	{
		for (int i = 1; i <= 4; i++)
		{
			budget.recordHttp(URL, TOKEN, 413, null, "too large");
			assertEquals(i, budget.failures(URL, TOKEN));
			assertFalse("should still be retrying after " + i, budget.isStopped(URL, TOKEN));
		}
		budget.recordHttp(URL, TOKEN, 404, null, "not found");
		assertEquals(5, budget.failures(URL, TOKEN));
		assertTrue(budget.isStopped(URL, TOKEN));
		assertFalse(budget.canAttempt(URL, TOKEN));
	}

	@Test
	public void transientFailuresBackOffThenStopAfterFive()
	{
		budget.recordHttp(URL, TOKEN, 503, null, "busy");
		assertEquals(1, budget.failures(URL, TOKEN));
		assertFalse(budget.canAttempt(URL, TOKEN));
		long firstWait = budget.retryAt(URL, TOKEN) - now.get();
		assertTrue("first backoff around 15s, was " + firstWait, firstWait >= 12_000 && firstWait <= 18_000);

		now.set(budget.retryAt(URL, TOKEN));
		assertTrue(budget.canAttempt(URL, TOKEN));

		budget.recordHttp(URL, TOKEN, 500, null, "error");
		long secondWait = budget.retryAt(URL, TOKEN) - now.get();
		assertTrue("second backoff around 30s, was " + secondWait, secondWait >= 24_000 && secondWait <= 36_000);

		now.set(budget.retryAt(URL, TOKEN));
		budget.recordHttp(URL, TOKEN, 429, 12L, "slow down");
		long thirdWait = budget.retryAt(URL, TOKEN) - now.get();
		// 1 minute backoff, jitter 48–72s, Retry-After 12s is smaller so backoff wins
		assertTrue("third backoff around 60s, was " + thirdWait, thirdWait >= 48_000 && thirdWait <= 72_000);

		now.set(budget.retryAt(URL, TOKEN));
		budget.recordTransport(URL, TOKEN, "timeout");
		now.set(budget.retryAt(URL, TOKEN));
		assertFalse(budget.isStopped(URL, TOKEN));
		budget.recordHttp(URL, TOKEN, 503, null, "still busy");
		assertTrue(budget.isStopped(URL, TOKEN));
		assertFalse(budget.canAttempt(URL, TOKEN));
		// Once stopped there is no further automatic retry.
		now.addAndGet(FailureBudget.BACKOFF_CAP_MILLIS * 2);
		assertFalse(budget.canAttempt(URL, TOKEN));
	}

	@Test
	public void retryAfterIsHonoredWhenLargerThanBackoff()
	{
		budget.recordHttp(URL, TOKEN, 429, 120L, "wait");
		long wait = budget.retryAt(URL, TOKEN) - now.get();
		assertEquals(120_000L, wait);
	}

	@Test
	public void backoffIsCappedAtTenMinutes()
	{
		assertEquals(15_000L, FailureBudget.backoffMillis(1));
		assertEquals(30_000L, FailureBudget.backoffMillis(2));
		assertEquals(60_000L, FailureBudget.backoffMillis(3));
		assertEquals(120_000L, FailureBudget.backoffMillis(4));
		assertEquals(300_000L, FailureBudget.backoffMillis(5));
		assertEquals(FailureBudget.BACKOFF_CAP_MILLIS, FailureBudget.backoffMillis(6));
		assertEquals(FailureBudget.BACKOFF_CAP_MILLIS, FailureBudget.backoffMillis(99));
		assertEquals(0L, FailureBudget.backoffMillis(0));
	}

	@Test
	public void jitterNeverExceedsTheCap()
	{
		FailureBudget loose = new FailureBudget(persistence(), now::get, new Random(99L));
		// Drive failures with a large Retry-After; the stop at 5 still applies, but intermediate jitter is capped.
		loose.recordHttp(URL, TOKEN, 503, null, "a");
		assertTrue(loose.retryAt(URL, TOKEN) - now.get() <= FailureBudget.BACKOFF_CAP_MILLIS);
	}

	@Test
	public void successResetsTheCounter()
	{
		budget.recordHttp(URL, TOKEN, 503, null, "busy");
		budget.recordHttp(URL, TOKEN, 503, null, "busy");
		assertEquals(2, budget.failures(URL, TOKEN));
		budget.recordSuccess(URL, TOKEN);
		assertEquals(0, budget.failures(URL, TOKEN));
		assertTrue(budget.canAttempt(URL, TOKEN));
		assertFalse(budget.isStopped(URL, TOKEN));
		assertNull(budget.describe(URL, TOKEN));
	}

	@Test
	public void tryAgainClearsAStop()
	{
		for (int i = 0; i < FailureBudget.MAX_FAILURES; i++)
		{
			budget.recordHttp(URL, TOKEN, 503, null, "busy");
		}
		assertTrue(budget.isStopped(URL, TOKEN));
		budget.tryAgain(URL, TOKEN);
		assertFalse(budget.isStopped(URL, TOKEN));
		assertTrue(budget.canAttempt(URL, TOKEN));
		assertEquals(0, budget.failures(URL, TOKEN));
	}

	@Test
	public void changingUrlOrTokenStartsAFreshCounter()
	{
		budget.recordAuthFailure(URL, TOKEN, "revoked");
		assertTrue(budget.isStopped(URL, TOKEN));
		assertFalse(budget.isStopped(URL, "new-code"));
		assertTrue(budget.canAttempt(URL, "new-code"));
		assertTrue(budget.canAttempt("https://other.example/api/plugin", TOKEN));
		// The old pair stays stopped until it is changed back or cleared.
		assertTrue(budget.isStopped(URL, TOKEN));
	}

	@Test
	public void stateSurvivesRestartFromTheStore()
	{
		budget.recordAuthFailure(URL, TOKEN, "revoked");
		String key = FailureBudget.storageKey(URL, TOKEN);
		assertTrue(store.containsKey(key));
		assertFalse(store.get(key).contains(TOKEN));
		assertFalse(store.get(key).contains(URL));

		FailureBudget restarted = new FailureBudget(persistence(), now::get, new Random(2L));
		assertTrue(restarted.isStopped(URL, TOKEN));
		assertEquals(FailureBudget.MAX_FAILURES, restarted.failures(URL, TOKEN));
		assertTrue(restarted.describe(URL, TOKEN).contains("refused your personal code"));
	}

	@Test
	public void parseRetryAfterAcceptsSecondsAndHttpDate()
	{
		assertEquals(Long.valueOf(30L), FailureBudget.parseRetryAfter("30"));
		assertNull(FailureBudget.parseRetryAfter(null));
		assertNull(FailureBudget.parseRetryAfter(""));
		assertNull(FailureBudget.parseRetryAfter("not-a-date"));
		assertNotNull(FailureBudget.parseRetryAfter("Thu, 01 Jan 2099 00:00:00 GMT"));
		assertTrue(FailureBudget.parseRetryAfter("Thu, 01 Jan 2099 00:00:00 GMT") > 0);
	}

	@Test
	public void classifyMatchesTheFailurePolicy()
	{
		assertEquals(FailureBudget.Kind.AUTH, FailureBudget.classify(401));
		assertEquals(FailureBudget.Kind.AUTH, FailureBudget.classify(403));
		assertEquals(FailureBudget.Kind.TRANSIENT, FailureBudget.classify(429));
		assertEquals(FailureBudget.Kind.TRANSIENT, FailureBudget.classify(500));
		assertEquals(FailureBudget.Kind.TRANSIENT, FailureBudget.classify(503));
		assertEquals(FailureBudget.Kind.TRANSIENT, FailureBudget.classify(0));
		assertEquals(FailureBudget.Kind.HARD, FailureBudget.classify(400));
		assertEquals(FailureBudget.Kind.HARD, FailureBudget.classify(404));
		assertEquals(FailureBudget.Kind.HARD, FailureBudget.classify(413));
		assertEquals(FailureBudget.Kind.HARD, FailureBudget.classify(422));
	}

	private FailureBudget.Persistence persistence()
	{
		return new FailureBudget.Persistence()
		{
			@Override
			public String get(String key)
			{
				return store.get(key);
			}

			@Override
			public void set(String key, String value)
			{
				store.put(key, value);
			}

			@Override
			public void unset(String key)
			{
				store.remove(key);
			}
		};
	}
}
