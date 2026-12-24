package com.arc1s.clansync;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Locale;
import java.util.UUID;

/**
 * Boss-pet evidence for the PvM Event. A new pet is the followed (or backpack) chat line,
 * then the collection-log line that names the pet. "Would have been followed" is ignored.
 */
final class PetDropDetector
{
	static final String DEFAULT_SOURCE = "Boss pet";
	static final int WINDOW_SECONDS = 15;

	enum Feeling
	{
		NEW,
		DUPLICATE,
		NONE
	}

	private boolean armed;
	private Instant armedAt;

	static Feeling feeling(String message)
	{
		String text = plain(message);
		if (text.isEmpty())
		{
			return Feeling.NONE;
		}
		String lower = text.toLowerCase(Locale.ROOT);
		if (lower.contains("would have been followed"))
		{
			return Feeling.DUPLICATE;
		}
		if (lower.contains("funny feeling like you're being followed")
			|| lower.contains("funny feeling like you are being followed")
			|| lower.contains("something weird sneaking into your backpack"))
		{
			return Feeling.NEW;
		}
		return Feeling.NONE;
	}

	static String collectionLogItem(String message)
	{
		String text = plain(message);
		String prefix = "New item added to your collection log:";
		if (text.length() < prefix.length() || !text.regionMatches(true, 0, prefix, 0, prefix.length()))
		{
			return null;
		}
		String item = text.substring(prefix.length()).trim();
		return item.isEmpty() ? null : item;
	}

	void onMessage(String message, Instant when)
	{
		Feeling kind = feeling(message);
		if (kind == Feeling.NEW)
		{
			armed = true;
			armedAt = when;
		}
		else if (kind == Feeling.DUPLICATE)
		{
			armed = false;
			armedAt = null;
		}
	}

	/** If a new-pet feeling is still in the window, consume the collection-log item name. */
	String takePetName(String message, Instant when)
	{
		if (!armed || armedAt == null || when == null)
		{
			return null;
		}
		if (when.isAfter(armedAt.plusSeconds(WINDOW_SECONDS)))
		{
			armed = false;
			armedAt = null;
			return null;
		}
		String item = collectionLogItem(message);
		if (item == null)
		{
			return null;
		}
		armed = false;
		armedAt = null;
		return item;
	}

	static LootRecord record(String player, String source, Integer killCount, int itemId, Instant when)
	{
		String src = source == null || source.isEmpty() ? DEFAULT_SOURCE : source;
		LootRecord record = new LootRecord();
		record.setUid(petUid(player, src, itemId, when.getEpochSecond() / 60));
		record.setPlayer(player);
		record.setType(LootSourceType.EVENT);
		record.setSource(src);
		record.setAmount(1);
		record.setKillCount(killCount);
		record.setRecordedAt(when.toString());
		record.getItems().add(new LootItem(itemId, 1));
		return record;
	}

	static String petUid(String player, String source, int itemId, long epochMinute)
	{
		String key = "pet|" + KillCountReport.lower(player) + "|" + source + "|" + itemId + "|" + epochMinute;
		return UUID.nameUUIDFromBytes(key.getBytes(StandardCharsets.UTF_8)).toString();
	}

	private static String plain(String message)
	{
		if (message == null)
		{
			return "";
		}
		return message.replaceAll("<[^>]*>", "").trim();
	}
}
