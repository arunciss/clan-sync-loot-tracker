package com.arc1s.clansync;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.Random;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

/**
 * Counts consecutive website failures for one website address + personal code, backs off, and can stop sending
 * until the user changes the URL or code, the next attempt succeeds, or they press Try again.
 * The pause is stored in the RuneLite config under a hash of the URL and code, never the code itself, so it
 * survives a client restart.
 */
final class FailureBudget
{
	static final int MAX_FAILURES = 5;
	static final long BACKOFF_CAP_MILLIS = 10 * 60_000L;
	/** 15s, 30s, 1m, 2m, 5m (then the cap of 10m). */
	static final long[] BACKOFF_MILLIS = {15_000L, 30_000L, 60_000L, 120_000L, 300_000L};
	static final String KEY_PREFIX = "failState.";

	enum Kind
	{
		AUTH,
		HARD,
		TRANSIENT
	}

	interface Persistence
	{
		String get(String key);

		void set(String key, String value);

		void unset(String key);
	}

	static final class State
	{
		final int failures;
		final boolean stopped;
		final long retryAt;
		final Kind kind;
		final String message;

		State(int failures, boolean stopped, long retryAt, Kind kind, String message)
		{
			this.failures = failures;
			this.stopped = stopped;
			this.retryAt = retryAt;
			this.kind = kind;
			this.message = message == null ? "" : message;
		}
	}

	private final Persistence persistence;
	private final LongSupplier clock;
	private final Random random;
	private final ConcurrentHashMap<String, State> memory = new ConcurrentHashMap<>();

	FailureBudget()
	{
		this(null, System::currentTimeMillis, new Random());
	}

	FailureBudget(Persistence persistence)
	{
		this(persistence, System::currentTimeMillis, new Random());
	}

	FailureBudget(Persistence persistence, LongSupplier clock, Random random)
	{
		this.persistence = persistence;
		this.clock = clock;
		this.random = random == null ? new Random() : random;
	}

	static Kind classify(int status)
	{
		if (status == 401 || status == 403)
		{
			return Kind.AUTH;
		}
		if (status == 429 || status >= 500 || status <= 0)
		{
			return Kind.TRANSIENT;
		}
		if (status >= 400 && status < 500)
		{
			return Kind.HARD;
		}
		return Kind.TRANSIENT;
	}

	/** SHA-256 of the trimmed URL and personal code. Never log or store the raw code under this value. */
	static String credentialHash(String endpoint, String token)
	{
		String material = (endpoint == null ? "" : endpoint.trim()) + '\n' + (token == null ? "" : token.trim());
		try
		{
			MessageDigest digest = MessageDigest.getInstance("SHA-256");
			byte[] hash = digest.digest(material.getBytes(StandardCharsets.UTF_8));
			StringBuilder hex = new StringBuilder(hash.length * 2);
			for (byte b : hash)
			{
				hex.append(String.format("%02x", b));
			}
			return hex.toString();
		}
		catch (NoSuchAlgorithmException e)
		{
			// SHA-256 is required on every JDK the plugin runs on.
			throw new IllegalStateException("SHA-256 is not available", e);
		}
	}

	static String storageKey(String endpoint, String token)
	{
		return KEY_PREFIX + credentialHash(endpoint, token);
	}

	/** Exponential backoff for this many consecutive failures, before jitter, capped at 10 minutes. */
	static long backoffMillis(int failures)
	{
		if (failures <= 0)
		{
			return 0L;
		}
		int index = Math.min(failures, BACKOFF_MILLIS.length) - 1;
		long base = BACKOFF_MILLIS[index];
		if (failures > BACKOFF_MILLIS.length)
		{
			base = BACKOFF_CAP_MILLIS;
		}
		return Math.min(base, BACKOFF_CAP_MILLIS);
	}

	/**
	 * Retry-After header: a number of seconds, or an HTTP-date. Null when missing or unusable.
	 */
	static Long parseRetryAfter(String header)
	{
		if (header == null)
		{
			return null;
		}
		String value = header.trim();
		if (value.isEmpty())
		{
			return null;
		}
		try
		{
			long seconds = Long.parseLong(value);
			return seconds < 0 ? 1L : seconds;
		}
		catch (NumberFormatException ignored)
		{
			try
			{
				long when = ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME.withLocale(Locale.US))
					.toInstant().toEpochMilli();
				long seconds = (when - System.currentTimeMillis() + 999) / 1000;
				return Math.max(1L, seconds);
			}
			catch (RuntimeException e)
			{
				return null;
			}
		}
	}

	synchronized State state(String endpoint, String token)
	{
		String key = storageKey(endpoint, token);
		State cached = memory.get(key);
		if (cached != null)
		{
			return cached;
		}
		if (persistence != null)
		{
			State loaded = decode(persistence.get(key));
			if (loaded != null)
			{
				memory.put(key, loaded);
				return loaded;
			}
		}
		return null;
	}

	boolean isStopped(String endpoint, String token)
	{
		State state = state(endpoint, token);
		return state != null && state.stopped;
	}

	boolean canAttempt(String endpoint, String token)
	{
		State state = state(endpoint, token);
		if (state == null)
		{
			return true;
		}
		if (state.stopped)
		{
			return false;
		}
		return clock.getAsLong() >= state.retryAt;
	}

	long retryAt(String endpoint, String token)
	{
		State state = state(endpoint, token);
		return state == null ? 0L : state.retryAt;
	}

	int failures(String endpoint, String token)
	{
		State state = state(endpoint, token);
		return state == null ? 0 : state.failures;
	}

	void recordSuccess(String endpoint, String token)
	{
		clear(endpoint, token);
	}

	void tryAgain(String endpoint, String token)
	{
		clear(endpoint, token);
	}

	void recordAuthFailure(String endpoint, String token, String message)
	{
		save(endpoint, token, new State(MAX_FAILURES, true, clock.getAsLong(), Kind.AUTH, clip(message)));
	}

	void recordTransport(String endpoint, String token, String message)
	{
		record(endpoint, token, Kind.TRANSIENT, null, message);
	}

	void recordHttp(String endpoint, String token, int status, Long retryAfterSeconds, String message)
	{
		Kind kind = classify(status);
		if (kind == Kind.AUTH)
		{
			recordAuthFailure(endpoint, token, message);
			return;
		}
		record(endpoint, token, kind, retryAfterSeconds, message);
	}

	/** User-visible explanation of a pause or wait, or null when sending may continue as usual. */
	String describe(String endpoint, String token)
	{
		State state = state(endpoint, token);
		if (state == null)
		{
			return null;
		}
		String last = state.message.isEmpty() ? "" : " Last error: " + state.message;
		if (state.stopped)
		{
			if (state.kind == Kind.AUTH)
			{
				return "Paused: the website refused your personal code (wrong, revoked, or you are no longer in the clan). "
					+ "Recording and sending are stopped. Enter a new code or press Try again to retry." + last;
			}
			return "Paused after " + state.failures + " failed attempts to reach the website. Nothing more will be sent "
				+ "until you press Try again or change the website URL or personal code." + last;
		}
		long wait = state.retryAt - clock.getAsLong();
		if (wait > 0)
		{
			return "Waiting " + formatWait(wait) + " before the next try." + last;
		}
		return state.message.isEmpty() ? null : state.message;
	}

	boolean needsTryAgain(String endpoint, String token)
	{
		return isStopped(endpoint, token);
	}

	private void record(String endpoint, String token, Kind kind, Long retryAfterSeconds, String message)
	{
		State previous = state(endpoint, token);
		int failures = (previous == null ? 0 : previous.failures) + 1;
		boolean stopped = failures >= MAX_FAILURES;
		long now = clock.getAsLong();
		long delay = 0L;
		if (!stopped)
		{
			delay = backoffMillis(failures);
			delay = jitter(delay);
			if (retryAfterSeconds != null)
			{
				delay = Math.max(delay, retryAfterSeconds * 1000L);
			}
		}
		save(endpoint, token, new State(failures, stopped, now + delay, kind, clip(message)));
	}

	private long jitter(long delay)
	{
		if (delay <= 0)
		{
			return 0L;
		}
		// 80–120% of the backoff, still capped at 10 minutes.
		double factor = 0.8 + random.nextDouble() * 0.4;
		long jittered = Math.round(delay * factor);
		return Math.min(Math.max(1L, jittered), BACKOFF_CAP_MILLIS);
	}

	private void save(String endpoint, String token, State state)
	{
		String key = storageKey(endpoint, token);
		memory.put(key, state);
		if (persistence != null)
		{
			persistence.set(key, encode(state));
		}
	}

	private void clear(String endpoint, String token)
	{
		String key = storageKey(endpoint, token);
		memory.remove(key);
		if (persistence != null)
		{
			persistence.unset(key);
		}
	}

	/** v1|failures|stopped|retryAt|kind|message  — never includes the URL or personal code. */
	static String encode(State state)
	{
		return "v1|" + state.failures + "|" + (state.stopped ? "1" : "0") + "|" + state.retryAt + "|"
			+ state.kind.name() + "|" + state.message.replace('\\', '/').replace('|', '/');
	}

	static State decode(String raw)
	{
		if (raw == null || raw.isEmpty())
		{
			return null;
		}
		String[] parts = raw.split("\\|", 6);
		if (parts.length < 5 || !"v1".equals(parts[0]))
		{
			return null;
		}
		try
		{
			int failures = Integer.parseInt(parts[1]);
			boolean stopped = "1".equals(parts[2]);
			long retryAt = Long.parseLong(parts[3]);
			Kind kind = Kind.valueOf(parts[4]);
			String message = parts.length > 5 ? parts[5] : "";
			return new State(failures, stopped, retryAt, kind, message);
		}
		catch (RuntimeException e)
		{
			return null;
		}
	}

	static String formatWait(long millis)
	{
		long seconds = Math.max(1L, (millis + 999) / 1000);
		if (seconds < 60)
		{
			return seconds + "s";
		}
		long minutes = seconds / 60;
		long rest = seconds % 60;
		return rest == 0 ? minutes + "m" : minutes + "m " + rest + "s";
	}

	private static String clip(String message)
	{
		if (message == null)
		{
			return "";
		}
		String text = message.trim();
		return text.length() > 180 ? text.substring(0, 180) + "..." : text;
	}
}
