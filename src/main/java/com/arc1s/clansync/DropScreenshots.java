package com.arc1s.clansync;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Screenshots of possible point-giving events (valuable drops, pets, level 92/99, XP milestones), kept in memory only,
 * keyed by the loot or skill event uid. One frame can serve every uid recorded at the same moment. A shot is dropped
 * after {@link #TTL_MILLIS}, when the website did not queue its event, or once its uploads are finished. Nothing is
 * written to disk.
 */
class DropScreenshots
{
	/** The website's upload token lives 15 minutes; a held image never outlives that either. */
	static final long TTL_MILLIS = 15 * 60_000L;
	/** At most this many frames are held at once (oldest dropped first). */
	static final int MAX_SHOTS = 8;

	/** One captured frame. {@code jpeg} is null while it is still being encoded. */
	static final class Shot
	{
		private final long createdAt;
		private volatile byte[] jpeg;
		private volatile boolean failed;

		Shot(long createdAt)
		{
			this.createdAt = createdAt;
		}

		boolean isReady()
		{
			return jpeg != null;
		}

		boolean isFailed()
		{
			return failed;
		}

		byte[] jpeg()
		{
			return jpeg;
		}

		long createdAt()
		{
			return createdAt;
		}
	}

	private final Map<String, Shot> byUid = new HashMap<>();

	/** Reserves one (not yet encoded) frame for these uids. */
	synchronized Shot reserve(Collection<String> uids, long now)
	{
		purge(now);
		Shot shot = new Shot(now);
		for (String uid : uids)
		{
			if (uid != null && !uid.isEmpty())
			{
				byUid.put(uid, shot);
			}
		}
		Set<Shot> distinct = new LinkedHashSet<>(byUid.values());
		while (distinct.size() > MAX_SHOTS)
		{
			Shot oldest = null;
			for (Shot s : distinct)
			{
				if (oldest == null || s.createdAt < oldest.createdAt)
				{
					oldest = s;
				}
			}
			removeShot(oldest);
			distinct.remove(oldest);
		}
		return shot;
	}

	synchronized void complete(Shot shot, byte[] jpeg)
	{
		if (jpeg == null || jpeg.length == 0)
		{
			fail(shot);
			return;
		}
		if (byUid.containsValue(shot))
		{
			shot.jpeg = jpeg;
		}
	}

	synchronized void fail(Shot shot)
	{
		shot.failed = true;
		shot.jpeg = null;
		removeShot(shot);
	}

	/** True while a usable (ready or still encoding) frame is held for this uid. */
	synchronized boolean has(String uid, long now)
	{
		return get(uid, now) != null;
	}

	/** The frame held for this uid, or null when there is none, it failed or it is older than the TTL. */
	synchronized Shot get(String uid, long now)
	{
		purge(now);
		Shot shot = uid == null ? null : byUid.get(uid);
		return shot == null || shot.failed ? null : shot;
	}

	/** Forgets this uid; the frame's bytes go once no uid refers to them. */
	synchronized void discard(String uid)
	{
		Shot shot = byUid.remove(uid);
		if (shot != null && !byUid.containsValue(shot))
		{
			shot.jpeg = null;
		}
	}

	synchronized void purge(long now)
	{
		List<Shot> expired = new ArrayList<>();
		for (Shot shot : byUid.values())
		{
			if (now - shot.createdAt >= TTL_MILLIS && !expired.contains(shot))
			{
				expired.add(shot);
			}
		}
		for (Shot shot : expired)
		{
			removeShot(shot);
		}
	}

	synchronized void clear()
	{
		for (Shot shot : byUid.values())
		{
			shot.jpeg = null;
		}
		byUid.clear();
	}

	synchronized int size()
	{
		return new LinkedHashSet<>(byUid.values()).size();
	}

	private void removeShot(Shot shot)
	{
		if (shot == null)
		{
			return;
		}
		Iterator<Map.Entry<String, Shot>> it = byUid.entrySet().iterator();
		while (it.hasNext())
		{
			if (it.next().getValue() == shot)
			{
				it.remove();
			}
		}
		shot.jpeg = null;
	}
}
