package com.arc1s.clansync;

import com.google.gson.Gson;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import javax.imageio.ImageIO;
import net.runelite.client.config.ConfigItem;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;
import okio.Buffer;
import org.junit.After;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/** 2.5.7 screenshots of point-giving events. Fixture server answers only; nothing reaches a real website. */
public class DropScreenshotTest
{
	private static final String TOKEN = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
	private static final String TOKEN2 = "fedcba9876543210fedcba9876543210fedcba9876543210fedcba9876543210";
	private static final String CODE = "PERSONAL-CODE-FIXTURE";
	private static final byte[] JPEG = {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE0, 1, 2, 3, 4};

	private final List<Request> requests = new ArrayList<>();
	private final List<String> bodies = new ArrayList<>();
	private final AtomicLong now = new AtomicLong(1_000_000L);
	private final ManualScheduler scheduler = new ManualScheduler();

	@After
	public void stop()
	{
		scheduler.shutdownNow();
	}

	// ---- which events are captured

	@Test
	public void regularKillsAreNeverCaptured()
	{
		assertFalse(LootCollector.isScreenshotCandidate(record(LootSourceType.NPC, 2_500, 120_000, 399_999), false));
		assertFalse(LootCollector.isScreenshotCandidate(record(LootSourceType.NPC), false));
		LootRecord noPrice = record(LootSourceType.NPC);
		noPrice.getItems().add(new LootItem(1, 1));
		assertFalse(LootCollector.isScreenshotCandidate(noPrice, false));
		assertFalse(LootCollector.isScreenshotCandidate(null, true));
	}

	@Test
	public void valuableItemsAndPetsAreCaptured()
	{
		assertTrue(LootCollector.isScreenshotCandidate(record(LootSourceType.NPC, 1_000, 400_000), false));
		assertTrue(LootCollector.isScreenshotCandidate(record(LootSourceType.EVENT, 3_055_897), false));
		assertTrue(LootCollector.isScreenshotCandidate(record(LootSourceType.CONTAINER, 900_000), false));
		assertTrue("pets have no price", LootCollector.isScreenshotCandidate(record(LootSourceType.EVENT, 0), true));
	}

	@Test
	public void pvpLootIsNeverCaptured()
	{
		assertFalse(LootCollector.isScreenshotCandidate(record(LootSourceType.PLAYER, 50_000_000), false));
		assertFalse(LootCollector.isScreenshotCandidate(record(LootSourceType.PLAYER, 0), true));
	}

	// ---- encoding

	@Test
	public void largeFramesBecomeASmallJpegWithoutMetadata() throws IOException
	{
		BufferedImage frame = noise(3840, 2160, 7);
		byte[] jpeg = ShotEncoder.encode(frame);
		assertNotNull(jpeg);
		assertTrue("<= 1 MB, was " + jpeg.length, jpeg.length <= ShotEncoder.MAX_BYTES);
		assertEquals((byte) 0xFF, jpeg[0]);
		assertEquals((byte) 0xD8, jpeg[1]);
		assertFalse("no EXIF block", indexOf(jpeg, "Exif".getBytes(StandardCharsets.US_ASCII)) >= 0);
		BufferedImage back = ImageIO.read(new ByteArrayInputStream(jpeg));
		assertEquals(1600, Math.max(back.getWidth(), back.getHeight()));
		assertEquals(900, back.getHeight());
	}

	@Test
	public void normalFramesKeepTheirSizeAndAlphaIsDropped() throws IOException
	{
		BufferedImage frame = new BufferedImage(765, 503, BufferedImage.TYPE_INT_ARGB);
		byte[] jpeg = ShotEncoder.encode(frame);
		BufferedImage back = ImageIO.read(new ByteArrayInputStream(jpeg));
		assertEquals(765, back.getWidth());
		assertEquals(503, back.getHeight());
		assertTrue(jpeg.length < 300_000);
	}

	@Test
	public void tinyFramesAreSkipped() throws IOException
	{
		assertNull(ShotEncoder.encode(new BufferedImage(10, 10, BufferedImage.TYPE_INT_RGB)));
		assertNull(ShotEncoder.encode(null));
	}

	// ---- memory store

	@Test
	public void framesAreHeldAtMostFifteenMinutes()
	{
		DropScreenshots shots = new DropScreenshots();
		DropScreenshots.Shot shot = shots.reserve(Arrays.asList("a", "b"), 0);
		shots.complete(shot, JPEG);
		assertTrue(shots.has("a", DropScreenshots.TTL_MILLIS - 1));
		assertFalse(shots.has("a", DropScreenshots.TTL_MILLIS));
		assertFalse(shots.has("b", DropScreenshots.TTL_MILLIS));
		assertNull("bytes released", shot.jpeg());
	}

	@Test
	public void onlyAFewFramesAreHeld()
	{
		DropScreenshots shots = new DropScreenshots();
		for (int i = 0; i < DropScreenshots.MAX_SHOTS + 3; i++)
		{
			shots.reserve(Collections.singletonList("uid" + i), i);
		}
		assertEquals(DropScreenshots.MAX_SHOTS, shots.size());
		assertFalse("oldest dropped first", shots.has("uid0", 20));
		assertTrue(shots.has("uid" + (DropScreenshots.MAX_SHOTS + 2), 20));
	}

	@Test
	public void oneFrameServesEveryUidOfTheMoment()
	{
		DropScreenshots shots = new DropScreenshots();
		DropScreenshots.Shot shot = shots.reserve(Arrays.asList("drop", "pet"), 0);
		shots.complete(shot, JPEG);
		shots.discard("drop");
		assertTrue(shots.has("pet", 1));
		assertNotNull(shot.jpeg());
		shots.discard("pet");
		assertNull(shot.jpeg());
	}

	@Test
	public void failedFramesAreForgotten()
	{
		DropScreenshots shots = new DropScreenshots();
		DropScreenshots.Shot shot = shots.reserve(Collections.singletonList("x"), 0);
		shots.complete(shot, null);
		assertFalse(shots.has("x", 1));
	}

	// ---- website reply

	@Test
	public void queuedListIsReadLoosely() throws IOException
	{
		SiteUploader uploader = uploader(200, "{\"status\":200,\"message\":\"ok\",\"data\":{\"queued\":["
			+ "{\"uid\":\"u1\",\"kind\":\"loot\",\"item_id\":29599,\"message_id\":870,\"needs_image\":true,\"upload_token\":\"" + TOKEN + "\",\"expires_in\":900},"
			+ "{\"uid\":\"u2\",\"kind\":\"skill\",\"message_id\":871,\"needs_image\":false},"
			+ "{\"uid\":\"u3\",\"needs_image\":true,\"upload_token\":\"not-a-token\"},"
			+ "5, null, {\"kind\":\"loot\"}]}}", null);
		SiteUploader.Reply reply = uploader.post("https://example.com/api/plugin/loot", CODE, new LootBatch());
		assertEquals(3, reply.queued.size());
		assertTrue(reply.queued.get(0).wantsImage());
		assertEquals(Integer.valueOf(29599), reply.queued.get(0).itemId);
		assertFalse(reply.queued.get(1).wantsImage());
		assertFalse("malformed token is ignored", reply.queued.get(2).wantsImage());
		assertFalse("toString never shows the token", reply.queued.get(0).toString().contains(TOKEN));
	}

	@Test
	public void olderWebsitesHaveNoQueuedList() throws IOException
	{
		for (String body : new String[]{"{\"status\":200,\"data\":{}}", "{\"status\":200,\"data\":[]}", "{\"status\":200}",
			"{\"status\":200,\"data\":{\"queued\":{}}}"})
		{
			assertTrue(uploader(200, body, null).post("https://example.com/api/plugin/loot", CODE, new LootBatch()).queued.isEmpty());
		}
	}

	// ---- image upload request

	@Test
	public void imageUploadIsMultipartWithTheTokenAndPersonalCode() throws IOException
	{
		SiteUploader uploader = uploader(200, "{\"status\":200,\"message\":\"Screenshot saved.\",\"data\":{\"message_id\":870}}", null);
		SiteUploader.ImageResult result = uploader.uploadImage("https://example.com/api/plugin/loot-image", CODE, TOKEN, JPEG);
		assertTrue(result.isSuccess());
		Request request = requests.get(0);
		assertEquals("POST", request.method());
		assertEquals("/api/plugin/loot-image", request.url().encodedPath());
		assertEquals(CODE, request.header(SiteUploader.MEMBER_HEADER));
		assertTrue(request.header("User-Agent").endsWith("/2.5.7"));
		assertTrue(request.body().contentType().toString().startsWith("multipart/form-data"));
		String body = bodies.get(0);
		assertTrue(body.contains("name=\"token\""));
		assertTrue(body.contains(TOKEN));
		assertTrue(body.contains("name=\"file\"; filename=\"screenshot.jpg\""));
		assertTrue(body.contains("Content-Type: image/jpeg"));
		assertFalse("the code travels only in the header", body.contains(CODE));
	}

	@Test
	public void imageUploadRefusesBadInputWithoutSending()
	{
		SiteUploader uploader = uploader(200, "{\"status\":200}", null);
		String[][] cases = {
			{"http://example.com/api/plugin/loot-image", CODE, TOKEN},
			{"https://example.com/api/plugin/loot-image", " ", TOKEN},
			{"https://example.com/api/plugin/loot-image", CODE, "short"},
			{"https://example.com/api/plugin/loot-image", CODE, TOKEN.toUpperCase()},
		};
		for (String[] c : cases)
		{
			try
			{
				uploader.uploadImage(c[0], c[1], c[2], JPEG);
				fail("expected IOException");
			}
			catch (IOException e)
			{
				assertFalse(e.getMessage().contains(TOKEN));
				assertFalse(e.getMessage().contains(CODE));
			}
		}
		try
		{
			uploader.uploadImage("https://example.com/api/plugin/loot-image", CODE, TOKEN, new byte[ShotEncoder.MAX_BYTES + 1]);
			fail("expected IOException");
		}
		catch (IOException e)
		{
			assertTrue(e.getMessage().contains("Nothing valid"));
		}
		assertTrue(requests.isEmpty());
	}

	@Test
	public void imageUploadReadsStatusInsideHttp200AndRetryAfter() throws IOException
	{
		assertEquals(403, uploader(200, "{\"status\":403,\"message\":\"API KEY WAS NOT FOUND OR ITS INCORRECT\",\"data\":[]}", null)
			.uploadImage("https://example.com/api/plugin/loot-image", CODE, TOKEN, JPEG).status);
		SiteUploader.ImageResult limited = uploader(429, "{\"status\":429,\"data\":{\"reason\":\"rate_limited\"}}", "120")
			.uploadImage("https://example.com/api/plugin/loot-image", CODE, TOKEN, JPEG);
		assertTrue(limited.isRetryable());
		assertEquals(Long.valueOf(120), limited.retryAfterSeconds);
		assertEquals("rate_limited", limited.reason);
		SiteUploader.ImageResult noHeader = uploader(429, "{\"status\":429,\"data\":{\"reason\":\"rate_limited\",\"retry_after\":600}}", null)
			.uploadImage("https://example.com/api/plugin/loot-image", CODE, TOKEN, JPEG);
		assertEquals(Long.valueOf(600), noHeader.retryAfterSeconds);
		assertEquals(502, uploader(200, "<html>proxy</html>", null).uploadImage("https://example.com/api/plugin/loot-image", CODE, TOKEN, JPEG).status);
	}

	@Test
	public void resolveSwapsAnyUploadSegment()
	{
		assertEquals("https://example.com/api/plugin/loot-image", SiteUploader.resolve("https://example.com/api/plugin", SiteUploader.LOOT_IMAGE_SEGMENT));
		assertEquals("https://example.com/api/plugin/loot-image", SiteUploader.resolve("https://example.com/api/plugin/loot", SiteUploader.LOOT_IMAGE_SEGMENT));
		assertEquals("https://example.com/api/plugin/loot", SiteUploader.resolve("https://example.com/api/plugin/loot-image", SiteUploader.LOOT_SEGMENT));
	}

	// ---- loot upload with and without screenshots

	@Test
	public void screenshotsOffSendsExactlyTheOldRequest() throws IOException
	{
		for (boolean screenshotsOn : new boolean[]{false, true})
		{
			requests.clear();
			bodies.clear();
			DropScreenshots shots = new DropScreenshots();
			LootQueue queue = queueWith("drop-1");
			LootSender sender = new LootSender(queue, uploader(200, "{\"status\":200,\"message\":\"ok\",\"data\":{}}", null), config(screenshotsOn, true));
			if (screenshotsOn)
			{
				// Screenshots on but nothing held for this batch: still the old request.
				sender.setImageHook(new DropImageUploader(null, config(true, true), shots, scheduler, now::get, () -> false));
			}
			sender.sendAll();
			assertEquals(1, requests.size());
			assertFalse(bodies.get(0).contains("imageUpload"));
		}
	}

	@Test
	public void toggleOffNeverOffersEvenWithAHeldFrame()
	{
		DropScreenshots shots = held("drop-1");
		LootQueue queue = queueWith("drop-1");
		LootSender sender = new LootSender(queue, uploader(200, "{\"status\":200,\"data\":{}}", null), config(false, true));
		sender.setImageHook(new DropImageUploader(null, config(false, true), shots, scheduler, now::get, () -> false));
		sender.sendAll();
		assertFalse(bodies.get(0).contains("imageUpload"));
	}

	@Test
	public void queuedDropGetsItsScreenshotUploaded() throws IOException
	{
		DropScreenshots shots = held("drop-1");
		String reply = "{\"status\":200,\"message\":\"ok\",\"data\":{\"queued\":[{\"uid\":\"drop-1\",\"kind\":\"loot\",\"item_id\":29599,"
			+ "\"message_id\":870,\"needs_image\":true,\"upload_token\":\"" + TOKEN + "\",\"expires_in\":900}]}}";
		SiteUploader uploader = routed(reply, "{\"status\":200,\"message\":\"Screenshot saved.\",\"data\":{}}");
		LootSender sender = new LootSender(queueWith("drop-1"), uploader, config(true, true));
		DropImageUploader images = new DropImageUploader(uploader, config(true, true), shots, scheduler, now::get, () -> false);
		sender.setImageHook(images);
		sender.sendAll();
		assertTrue(bodies.get(0).contains("\"imageUpload\":true"));
		assertEquals("upload waits for the worker thread", 1, requests.size());
		scheduler.runAll();
		assertEquals(2, requests.size());
		assertEquals("/api/plugin/loot-image", requests.get(1).url().encodedPath());
		assertTrue(bodies.get(1).contains(TOKEN));
		assertFalse("frame released after the upload", shots.has("drop-1", now.get()));
		assertEquals(0, images.openJobs());
	}

	@Test
	public void twoQueuedItemsFromOneDropShareTheFrame() throws IOException
	{
		DropScreenshots shots = held("drop-1");
		String reply = "{\"status\":200,\"data\":{\"queued\":["
			+ "{\"uid\":\"drop-1\",\"kind\":\"loot\",\"item_id\":1,\"needs_image\":true,\"upload_token\":\"" + TOKEN + "\"},"
			+ "{\"uid\":\"drop-1\",\"kind\":\"loot\",\"item_id\":2,\"needs_image\":true,\"upload_token\":\"" + TOKEN2 + "\"}]}}";
		SiteUploader uploader = routed(reply, "{\"status\":200,\"data\":{}}");
		LootSender sender = new LootSender(queueWith("drop-1"), uploader, config(true, true));
		sender.setImageHook(new DropImageUploader(uploader, config(true, true), shots, scheduler, now::get, () -> false));
		sender.sendAll();
		scheduler.runAll();
		assertEquals(3, requests.size());
		assertTrue(bodies.get(1).contains(TOKEN));
		assertTrue(bodies.get(2).contains(TOKEN2));
		assertFalse(shots.has("drop-1", now.get()));
	}

	@Test
	public void notQueuedOrAlreadyPhotographedOrOldSiteMeansNoUpload() throws IOException
	{
		String[] replies = {
			"{\"status\":200,\"data\":{\"queued\":[{\"uid\":\"drop-1\",\"needs_image\":false,\"message_id\":870}]}}",
			"{\"status\":200,\"data\":{\"queued\":[]}}",
			"{\"status\":200,\"data\":{}}",
			"{\"status\":200,\"data\":{\"queued\":[{\"uid\":\"other\",\"needs_image\":true,\"upload_token\":\"" + TOKEN + "\"}]}}",
		};
		for (String reply : replies)
		{
			requests.clear();
			bodies.clear();
			DropScreenshots shots = held("drop-1");
			SiteUploader uploader = routed(reply, "{\"status\":200}");
			LootSender sender = new LootSender(queueWith("drop-1"), uploader, config(true, true));
			sender.setImageHook(new DropImageUploader(uploader, config(true, true), shots, scheduler, now::get, () -> false));
			sender.sendAll();
			scheduler.runAll();
			assertEquals(reply, 1, requests.size());
			assertFalse("frame discarded: " + reply, shots.has("drop-1", now.get()));
		}
	}

	// ---- retry rules

	@Test
	public void finalRefusalsAreNotRetried() throws IOException
	{
		for (int status : new int[]{400, 401, 403, 404, 409, 410, 413, 500})
		{
			requests.clear();
			DropScreenshots shots = held("drop-1");
			DropImageUploader images = images(shots, uploader(status, "{\"status\":" + status + ",\"data\":{\"reason\":\"x\"}}", null));
			images.accepted("https://example.com/api/plugin", batchWith("drop-1"), queued("drop-1", TOKEN));
			scheduler.runAll();
			assertEquals("HTTP " + status, 1, requests.size());
			assertFalse(shots.has("drop-1", now.get()));
			assertEquals(0, images.openJobs());
		}
	}

	@Test
	public void rateLimitAndBusyAreRetriedAfterRetryAfter() throws IOException
	{
		List<Integer> codes = new ArrayList<>(Arrays.asList(429, 503, 200));
		OkHttpClient http = new OkHttpClient.Builder().addInterceptor(chain ->
		{
			requests.add(chain.request());
			int code = codes.remove(0);
			Response.Builder b = new Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(code).message("X")
				.body(ResponseBody.create(MediaType.parse("application/json"), "{\"status\":" + code + "}"));
			if (code == 429)
			{
				b.header("Retry-After", "120");
			}
			return b.build();
		}).build();
		DropScreenshots shots = held("drop-1");
		DropImageUploader images = images(shots, new SiteUploader(http, new Gson()));
		images.accepted("https://example.com/api/plugin", batchWith("drop-1"), queued("drop-1", TOKEN));
		scheduler.runNext();
		assertEquals(1, requests.size());
		assertEquals("Retry-After 120 s", 120_000L, scheduler.lastDelay);
		scheduler.runNext();
		assertEquals(2, requests.size());
		assertEquals("503 without Retry-After waits 30 s", 30_000L, scheduler.lastDelay);
		scheduler.runNext();
		assertEquals(3, requests.size());
		assertEquals(0, images.openJobs());
	}

	@Test
	public void retryAfterBeyondTheTokenLifetimeGivesUp() throws IOException
	{
		DropScreenshots shots = held("drop-1");
		DropImageUploader images = images(shots, uploader(429, "{\"status\":429}", "3600"));
		images.accepted("https://example.com/api/plugin", batchWith("drop-1"), queued("drop-1", TOKEN));
		scheduler.runAll();
		assertEquals(1, requests.size());
		assertEquals(0, images.openJobs());
	}

	@Test
	public void expiredTokenOrPausedCodeUploadsNothing() throws IOException
	{
		DropScreenshots shots = held("drop-1");
		DropImageUploader images = images(shots, uploader(200, "{\"status\":200}", null));
		images.accepted("https://example.com/api/plugin", batchWith("drop-1"), queued("drop-1", TOKEN));
		now.addAndGet(15 * 60_000L);
		scheduler.runAll();
		assertTrue(requests.isEmpty());

		DropScreenshots shots2 = held("drop-2");
		AtomicBoolean paused = new AtomicBoolean(true);
		DropImageUploader images2 = new DropImageUploader(uploader(200, "{\"status\":200}", null), config(true, true), shots2, scheduler, now::get, paused::get);
		images2.accepted("https://example.com/api/plugin", batchWith("drop-2"), queued("drop-2", TOKEN));
		scheduler.runAll();
		assertTrue(requests.isEmpty());
		assertFalse(shots2.has("drop-2", now.get()));
	}

	@Test
	public void waitsForAFrameStillBeingEncoded() throws IOException
	{
		DropScreenshots shots = new DropScreenshots();
		DropScreenshots.Shot shot = shots.reserve(Collections.singletonList("drop-1"), now.get());
		DropImageUploader images = images(shots, uploader(200, "{\"status\":200}", null));
		images.accepted("https://example.com/api/plugin", batchWith("drop-1"), queued("drop-1", TOKEN));
		scheduler.runNext();
		assertTrue(requests.isEmpty());
		assertEquals(DropImageUploader.NOT_READY_RETRY_MILLIS, scheduler.lastDelay);
		shots.complete(shot, JPEG);
		scheduler.runAll();
		assertEquals(1, requests.size());
	}

	@Test
	public void networkErrorsAreRetriedTwice()
	{
		OkHttpClient http = new OkHttpClient.Builder().addInterceptor(chain ->
		{
			requests.add(chain.request());
			throw new IOException("offline");
		}).build();
		DropScreenshots shots = held("drop-1");
		DropImageUploader images = images(shots, new SiteUploader(http, new Gson()));
		images.accepted("https://example.com/api/plugin", batchWith("drop-1"), queued("drop-1", TOKEN));
		scheduler.runAll();
		assertEquals(1 + DropImageUploader.MAX_TRANSPORT_RETRIES, requests.size());
		assertEquals(0, images.openJobs());
	}

	@Test
	public void turningScreenshotsOffDropsHeldFrames()
	{
		DropScreenshots shots = held("drop-1");
		DropImageUploader images = images(shots, uploader(200, "{\"status\":200}", null));
		images.clear();
		assertFalse(shots.has("drop-1", now.get()));
	}

	@Test
	public void tokensNeverAppearInToString()
	{
		DropImageUploader.Job job = new DropImageUploader.Job("u", TOKEN, "https://example.com/api/plugin/loot-image", 0);
		assertFalse(job.toString().contains(TOKEN));
	}

	// ---- settings

	@Test
	public void settingsDefaultOnAndSitRightAfterTheUploadToggle() throws Exception
	{
		ClanSyncConfig defaults = new ClanSyncConfig()
		{
		};
		assertTrue(defaults.dropScreenshots());
		assertTrue(defaults.hidePrivateChatInScreenshot());
		assertFalse("loot upload itself stays off by default", defaults.trackLoot());
		ConfigItem upload = item("trackLoot");
		ConfigItem shot = item("dropScreenshots");
		ConfigItem hide = item("hidePrivateChatInScreenshot");
		assertEquals("Screenshot point-giving drops", shot.name());
		assertEquals("Hide private and friends chat", hide.name());
		assertEquals(upload.position() + 1, shot.position());
		assertEquals(upload.position() + 2, hide.position());
		assertEquals(upload.section(), shot.section());
		assertEquals(upload.section(), hide.section());
	}

	@Test
	public void screenshotsNeedLootUploadsOn()
	{
		assertFalse(DropImageUploader.enabled(config(true, false)));
		assertFalse(DropImageUploader.enabled(config(false, true)));
		assertTrue(DropImageUploader.enabled(config(true, true)));
	}

	// ---- private chat

	@Test
	public void privateAndFriendsChatLinesAreRecognised()
	{
		String fc = "Arc1s FC";
		assertTrue(ScreenshotCapture.ChatPrivacy.isPrivateOrFriendsChat("From <col=0000ff>Friend</col>: hi", fc));
		assertTrue(ScreenshotCapture.ChatPrivacy.isPrivateOrFriendsChat("To Friend: secret", fc));
		assertTrue(ScreenshotCapture.ChatPrivacy.isPrivateOrFriendsChat("[<col=0000ff>Arc1s\u00A0FC</col>] Someone:", fc));
		assertTrue(ScreenshotCapture.ChatPrivacy.isPrivateOrFriendsChat("[arc1s fc] Someone: gz", fc));
		assertFalse("clan chat stays", ScreenshotCapture.ChatPrivacy.isPrivateOrFriendsChat("[PvM L1etuva] Someone: gz", fc));
		assertFalse("game messages stay", ScreenshotCapture.ChatPrivacy.isPrivateOrFriendsChat("Valuable drop: Twisted bow (1,200,000,000 coins)", fc));
		assertFalse("public chat stays", ScreenshotCapture.ChatPrivacy.isPrivateOrFriendsChat("Zezima: nice", fc));
		assertFalse(ScreenshotCapture.ChatPrivacy.isPrivateOrFriendsChat("[Arc1s FC] Someone: hi", null));
		assertFalse(ScreenshotCapture.ChatPrivacy.isPrivateOrFriendsChat(null, fc));
		assertFalse(ScreenshotCapture.ChatPrivacy.isPrivateOrFriendsChat("Today is a good day", fc));
	}

	// ---- helpers

	private static ConfigItem item(String method) throws NoSuchMethodException
	{
		Method m = ClanSyncConfig.class.getMethod(method);
		return m.getAnnotation(ConfigItem.class);
	}

	private DropImageUploader images(DropScreenshots shots, SiteUploader uploader)
	{
		return new DropImageUploader(uploader, config(true, true), shots, scheduler, now::get, () -> false);
	}

	private DropScreenshots held(String uid)
	{
		DropScreenshots shots = new DropScreenshots();
		shots.complete(shots.reserve(Collections.singletonList(uid), now.get()), JPEG);
		return shots;
	}

	private static List<SiteUploader.Queued> queued(String uid, String token)
	{
		return Collections.singletonList(new SiteUploader.Queued(uid, "loot", 29599, true, token, 900));
	}

	private static LootBatch batchWith(String uid)
	{
		LootBatch batch = new LootBatch();
		LootRecord record = record(LootSourceType.NPC, 3_055_897);
		record.setUid(uid);
		batch.getRecords().add(record);
		return batch;
	}

	private static LootQueue queueWith(String uid)
	{
		LootQueue queue = new LootQueue(new MemoryStore(), new Gson());
		LootRecord record = record(LootSourceType.NPC, 3_055_897);
		record.setUid(uid);
		record.setPlayer("Me");
		record.setSource("Branda the Fire Queen");
		record.setRecordedAt(Instant.now().toString());
		queue.add(record, Collections.singletonMap(1, "Item"), Collections.singletonMap(1, true));
		return queue;
	}

	private static LootRecord record(LootSourceType type, int... prices)
	{
		LootRecord record = new LootRecord();
		record.setType(type);
		record.setSource("Boss");
		int id = 1;
		for (int price : prices)
		{
			LootItem item = new LootItem(id++, 1);
			item.setPrice(price);
			record.getItems().add(item);
		}
		return record;
	}

	private static ClanSyncConfig config(boolean screenshots, boolean upload)
	{
		return new ClanSyncConfig()
		{
			@Override
			public String endpoint()
			{
				return "https://example.com/api/plugin";
			}

			@Override
			public String memberToken()
			{
				return CODE;
			}

			@Override
			public boolean trackLoot()
			{
				return upload;
			}

			@Override
			public boolean dropScreenshots()
			{
				return screenshots;
			}
		};
	}

	private SiteUploader uploader(int code, String body, String retryAfter)
	{
		OkHttpClient http = new OkHttpClient.Builder().addInterceptor(chain ->
		{
			record(chain.request());
			Response.Builder b = new Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(code).message("X")
				.body(ResponseBody.create(MediaType.parse("application/json"), body));
			if (retryAfter != null)
			{
				b.header("Retry-After", retryAfter);
			}
			return b.build();
		}).build();
		return new SiteUploader(http, new Gson());
	}

	/** Fixture site: /loot answers {@code lootReply}, /loot-image answers {@code imageReply}. */
	private SiteUploader routed(String lootReply, String imageReply)
	{
		OkHttpClient http = new OkHttpClient.Builder().addInterceptor(chain ->
		{
			record(chain.request());
			String body = chain.request().url().encodedPath().endsWith("/loot-image") ? imageReply : lootReply;
			return new Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
				.body(ResponseBody.create(MediaType.parse("application/json"), body)).build();
		}).build();
		return new SiteUploader(http, new Gson());
	}

	private void record(Request request) throws IOException
	{
		requests.add(request);
		Buffer buffer = new Buffer();
		if (request.body() != null)
		{
			request.body().writeTo(buffer);
		}
		bodies.add(buffer.readString(StandardCharsets.ISO_8859_1));
	}

	private static BufferedImage noise(int w, int h, long seed)
	{
		BufferedImage image = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
		Random random = new Random(seed);
		for (int y = 0; y < h; y++)
		{
			for (int x = 0; x < w; x++)
			{
				image.setRGB(x, y, random.nextInt(0xFFFFFF));
			}
		}
		return image;
	}

	private static int indexOf(byte[] haystack, byte[] needle)
	{
		outer:
		for (int i = 0; i + needle.length <= haystack.length; i++)
		{
			for (int j = 0; j < needle.length; j++)
			{
				if (haystack[i + j] != needle[j])
				{
					continue outer;
				}
			}
			return i;
		}
		return -1;
	}

	/** Runs scheduled work only when the test says so, and remembers the last delay asked for. */
	private static final class ManualScheduler extends ScheduledThreadPoolExecutor
	{
		private final List<Runnable> tasks = new ArrayList<>();
		long lastDelay = -1;

		ManualScheduler()
		{
			super(1);
		}

		@Override
		public ScheduledFuture<?> schedule(Runnable command, long delay, TimeUnit unit)
		{
			tasks.add(command);
			lastDelay = unit.toMillis(delay);
			return null;
		}

		void runNext()
		{
			tasks.remove(0).run();
		}

		void runAll()
		{
			int guard = 0;
			while (!tasks.isEmpty() && guard++ < 100)
			{
				runNext();
			}
		}
	}
}
