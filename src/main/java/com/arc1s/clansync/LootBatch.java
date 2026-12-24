package com.arc1s.clansync;

import com.google.gson.annotations.SerializedName;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import lombok.Data;

@Data
public class LootBatch
{
	public static final int SCHEMA_VERSION = 2;

	private int schemaVersion = SCHEMA_VERSION;
	private List<LootRecord> records = new ArrayList<>();
	private List<KillTime> killTimes = new ArrayList<>();
	// Optional (added after schema 2): older sites ignore it, older queue files load it as empty.
	private List<RaidRun> raidRuns = new ArrayList<>();
	// Optional (added in 2.5.0): level-ups to 92/99 and XP milestones. Sites that do not know it ignore it and the
	// plugin keeps these queued until the site confirms it stores them.
	private List<SkillEvent> skillEvents = new ArrayList<>();
	// Optional (added in 2.5.3): every "Your X kill count is: N" message. Kept until the site answers killCounts=true.
	private List<KillCountReport> killCounts = new ArrayList<>();
	// Optional (added in 2.5.7): true only when the plugin holds a screenshot for something in this batch. Null is not
	// sent at all, so the request is the same as 2.5.6 when screenshots are off. Sites that do not know it ignore it.
	private Boolean imageUpload;
	// Optional: whether the player's loot is shown on the public loot comparison page. Set from the plugin setting
	// on every upload; null is not sent. Only applied by websites that know it, and only for a personal code.
	@SerializedName("public_loot")
	private Boolean publicLoot;
	private Map<Integer, String> itemNames = new TreeMap<>();
	private Map<Integer, Boolean> itemTradeable = new TreeMap<>();
}
