package com.arc1s.clansync;

import java.time.Instant;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;

public class PetDropTest
{
	private static final Instant WHEN = Instant.parse("2026-11-25T09:40:00Z");

	@Test
	public void followedChatIsANewPetAndNotAKillCount()
	{
		assertSame(PetDropDetector.Feeling.NEW,
			PetDropDetector.feeling("You have a funny feeling like you're being followed."));
		assertSame(PetDropDetector.Feeling.NEW,
			PetDropDetector.feeling("<col=ef1020>You feel something weird sneaking into your backpack.</col>"));
		assertSame(PetDropDetector.Feeling.DUPLICATE,
			PetDropDetector.feeling("You have a funny feeling like you would have been followed..."));
		assertSame(PetDropDetector.Feeling.NONE,
			PetDropDetector.feeling("New item added to your collection log: Olmlet"));
		assertNull(new KillCountParser().parse("You have a funny feeling like you're being followed.", 1));
	}

	@Test
	public void collectionLogNamesThePetAfterTheFollowedLine()
	{
		PetDropDetector pets = new PetDropDetector();
		assertNull(pets.takePetName("New item added to your collection log: Olmlet", WHEN));
		pets.onMessage("You have a funny feeling like you're being followed.", WHEN);
		assertEquals("Olmlet", pets.takePetName(
			"<col=ef1020>New item added to your collection log: Olmlet</col>", WHEN.plusSeconds(2)));
		assertNull(pets.takePetName("New item added to your collection log: Olmlet", WHEN.plusSeconds(3)));
	}

	@Test
	public void alreadyOwnedPetDoesNotArmAndLateLogIsIgnored()
	{
		PetDropDetector pets = new PetDropDetector();
		pets.onMessage("You have a funny feeling like you would have been followed...", WHEN);
		assertNull(pets.takePetName("New item added to your collection log: Olmlet", WHEN.plusSeconds(1)));
		pets.onMessage("You have a funny feeling like you're being followed.", WHEN);
		assertNull(pets.takePetName("New item added to your collection log: Olmlet", WHEN.plusSeconds(16)));
	}

	@Test
	public void lootRecordIsAnEventWithThePetItem()
	{
		LootRecord record = PetDropDetector.record("Arc1s", "Chambers of Xeric", 1302, 20851, WHEN);
		assertEquals(LootSourceType.EVENT, record.getType());
		assertEquals("Chambers of Xeric", record.getSource());
		assertEquals(Integer.valueOf(1302), record.getKillCount());
		assertEquals(20851, record.getItems().get(0).getId());
		assertEquals(1, record.getItems().get(0).getQuantity());
		assertEquals(PetDropDetector.petUid("Arc1s", "Chambers of Xeric", 20851, WHEN.getEpochSecond() / 60), record.getUid());
		assertEquals(PetDropDetector.DEFAULT_SOURCE, PetDropDetector.record("Me", null, null, 1, WHEN).getSource());
	}
}
