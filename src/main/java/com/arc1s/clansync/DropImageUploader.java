package com.arc1s.clansync;

import java.io.IOException;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;
import lombok.extern.slf4j.Slf4j;

/**
 * Uploads a held screenshot for each event the website queued with {@code needs_image} and a single-use token.
 * Runs only on its own worker thread, never on the client thread or the loot upload thread.
 *
 * <p>Retry rules: HTTP 400, 409, 410 and 413 (and every other refusal) are final. 429 and 503 are retried after the
 * website's Retry-After, while the token is still valid. Network errors are retried twice. Tokens and the personal code
 * are never logged.</p>
 */
@Slf4j
class DropImageUploader implements LootSender.ImageHook
{
	static final int MAX_ATTEMPTS = 5;
	static final int MAX_TRANSPORT_RETRIES = 2;
	static final long TRANSPORT_RETRY_SECONDS = 30;
	/** Still being encoded: look again shortly. */
	static final long NOT_READY_RETRY_MILLIS = 1_000;
	/** Stop this long before the token runs out, so a slow upload does not arrive with an expired token. */
	static final long EXPIRY_MARGIN_MILLIS = 30_000;

	private final SiteUploader uploader;
	private final ClanSyncConfig config;
	private final DropScreenshots shots;
	private final ScheduledExecutorService worker;
	private final LongSupplier clock;
	/** True while uploads must not happen (for example the website refused the personal code). */
	private final BooleanSupplier paused;
	private final Map<String, Integer> openJobs = new HashMap<>();

	DropImageUploader(SiteUploader uploader, ClanSyncConfig config, DropScreenshots shots, ScheduledExecutorService worker,
		LongSupplier clock, BooleanSupplier paused)
	{
		this.uploader = uploader;
		this.config = config;
		this.shots = shots;
		this.worker = worker;
		this.clock = clock;
		this.paused = paused;
	}

	/** Screenshots are on and the upload they depend on is on. */
	static boolean enabled(ClanSyncConfig config)
	{
		return config.trackLoot() && config.dropScreenshots() && LootSender.isConfigured(config);
	}

	@Override
	public boolean offers(LootBatch batch)
	{
		if (!enabled(config))
		{
			return false;
		}
		long now = clock.getAsLong();
		for (String uid : uids(batch))
		{
			if (shots.has(uid, now))
			{
				return true;
			}
		}
		return false;
	}

	@Override
	public void accepted(String endpoint, LootBatch batch, List<SiteUploader.Queued> queued)
	{
		Set<String> batchUids = uids(batch);
		Set<String> scheduled = new HashSet<>();
		String url = SiteUploader.resolve(endpoint, SiteUploader.LOOT_IMAGE_SEGMENT);
		long now = clock.getAsLong();
		if (url != null && enabled(config) && queued != null)
		{
			for (SiteUploader.Queued entry : queued)
			{
				if (entry == null || !entry.wantsImage() || !batchUids.contains(entry.uid) || !shots.has(entry.uid, now))
				{
					continue;
				}
				long ttl = Math.min(Math.max(entry.expiresInSeconds, 0), 900) * 1000L;
				Job job = new Job(entry.uid, entry.uploadToken, url, now + ttl - EXPIRY_MARGIN_MILLIS);
				if (submit(job, 0))
				{
					scheduled.add(entry.uid);
				}
			}
		}
		// The website did not ask for these (not queued, already has a photo, or an older website): forget the frame now.
		for (String uid : batchUids)
		{
			if (!scheduled.contains(uid))
			{
				synchronized (openJobs)
				{
					if (!openJobs.containsKey(uid))
					{
						shots.discard(uid);
					}
				}
			}
		}
	}

	/** Drops every held frame (plugin stopped or screenshots turned off). */
	void clear()
	{
		synchronized (openJobs)
		{
			openJobs.clear();
		}
		shots.clear();
	}

	int openJobs()
	{
		synchronized (openJobs)
		{
			int n = 0;
			for (int count : openJobs.values())
			{
				n += count;
			}
			return n;
		}
	}

	private boolean submit(Job job, long delayMillis)
	{
		synchronized (openJobs)
		{
			openJobs.merge(job.uid, 1, Integer::sum);
		}
		try
		{
			worker.schedule(() -> run(job), Math.max(0, delayMillis), TimeUnit.MILLISECONDS);
			return true;
		}
		catch (RejectedExecutionException e)
		{
			finish(job);
			return false;
		}
	}

	private void reschedule(Job job, long delayMillis)
	{
		try
		{
			worker.schedule(() -> run(job), Math.max(0, delayMillis), TimeUnit.MILLISECONDS);
		}
		catch (RejectedExecutionException e)
		{
			finish(job);
		}
	}

	/** One attempt; reschedules itself when allowed. Package-private for tests. */
	void run(Job job)
	{
		try
		{
			long now = clock.getAsLong();
			if (!enabled(config) || paused.getAsBoolean() || now >= job.deadline)
			{
				finish(job);
				return;
			}
			DropScreenshots.Shot shot = shots.get(job.uid, now);
			if (shot == null)
			{
				finish(job);
				return;
			}
			if (!shot.isReady())
			{
				reschedule(job, NOT_READY_RETRY_MILLIS);
				return;
			}
			byte[] jpeg = shot.jpeg();
			if (jpeg == null)
			{
				finish(job);
				return;
			}
			job.attempts++;
			SiteUploader.ImageResult result;
			try
			{
				result = uploader.uploadImage(job.url, config.memberToken(), job.token, jpeg);
			}
			catch (IOException e)
			{
				if (job.transportRetries++ < MAX_TRANSPORT_RETRIES && job.attempts < MAX_ATTEMPTS
					&& now + TRANSPORT_RETRY_SECONDS * 1000 < job.deadline)
				{
					log.debug("Screenshot upload failed, will retry: {}", e.getClass().getSimpleName());
					reschedule(job, TRANSPORT_RETRY_SECONDS * 1000);
				}
				else
				{
					log.debug("Screenshot upload failed: {}", e.getClass().getSimpleName());
					finish(job);
				}
				return;
			}
			if (result.isSuccess())
			{
				log.debug("Screenshot sent for a queued event");
				finish(job);
				return;
			}
			if (result.isRetryable())
			{
				long wait = (result.retryAfterSeconds != null && result.retryAfterSeconds > 0 ? result.retryAfterSeconds : (result.status == 429 ? 60 : 30)) * 1000L;
				if (job.attempts < MAX_ATTEMPTS && now + wait < job.deadline)
				{
					log.debug("Screenshot upload postponed: HTTP {}", result.status);
					reschedule(job, wait);
					return;
				}
			}
			// 400 / 409 / 410 / 413 and every other refusal: final.
			log.debug("Screenshot not accepted: HTTP {} ({})", result.status, result.reason == null ? "-" : SiteUploader.ascii(result.reason));
			finish(job);
		}
		catch (RuntimeException e)
		{
			log.debug("Screenshot upload error", e);
			finish(job);
		}
	}

	private void finish(Job job)
	{
		synchronized (openJobs)
		{
			Integer left = openJobs.get(job.uid);
			if (left == null || left <= 1)
			{
				openJobs.remove(job.uid);
				shots.discard(job.uid);
			}
			else
			{
				openJobs.put(job.uid, left - 1);
			}
		}
	}

	private static Set<String> uids(LootBatch batch)
	{
		Set<String> uids = new HashSet<>();
		if (batch == null)
		{
			return uids;
		}
		if (batch.getRecords() != null)
		{
			batch.getRecords().forEach(record -> uids.add(record.getUid()));
		}
		if (batch.getSkillEvents() != null)
		{
			batch.getSkillEvents().forEach(event -> uids.add(event.getUid()));
		}
		uids.remove(null);
		return uids;
	}

	/** One upload for one queued row. The token is single use and never logged. */
	static final class Job
	{
		final String uid;
		final String token;
		final String url;
		final long deadline;
		int attempts;
		int transportRetries;

		Job(String uid, String token, String url, long deadline)
		{
			this.uid = uid;
			this.token = token;
			this.url = url;
			this.deadline = deadline;
		}

		@Override
		public String toString()
		{
			return "Job{attempts=" + attempts + "}";
		}
	}
}
