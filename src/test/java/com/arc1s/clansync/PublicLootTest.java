package com.arc1s.clansync;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import net.runelite.client.config.ConfigItem;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;
import okio.Buffer;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class PublicLootTest
{
	private final List<Request> requests = new ArrayList<>();
	private final List<String> bodies = new ArrayList<>();

	private static ClanSyncConfig defaults()
	{
		return new ClanSyncConfig()
		{
		};
	}

	private static ClanSyncConfig config(String endpoint, String code, boolean publicLoot)
	{
		return new ClanSyncConfig()
		{
			@Override
			public String endpoint()
			{
				return endpoint;
			}

			@Override
			public String memberToken()
			{
				return code;
			}

			@Override
			public boolean trackLoot()
			{
				return true;
			}

			@Override
			public boolean publicLoot()
			{
				return publicLoot;
			}
		};
	}

	private SiteUploader uploader(int code, String body, String retryAfter)
	{
		OkHttpClient client = new OkHttpClient.Builder().addInterceptor(chain ->
		{
			Request request = chain.request();
			requests.add(request);
			Buffer buffer = new Buffer();
			if (request.body() != null)
			{
				request.body().writeTo(buffer);
			}
			bodies.add(buffer.readUtf8());
			Response.Builder response = new Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(code).message("X")
				.body(ResponseBody.create(MediaType.parse("application/json"), body));
			if (retryAfter != null)
			{
				response.header("Retry-After", retryAfter);
			}
			return response.build();
		}).build();
		return new SiteUploader(client, new Gson());
	}

	private LootQueue queueWith(String uid) throws IOException
	{
		LootQueue queue = new LootQueue(new MemoryStore(), new Gson());
		LootRecord record = new LootRecord();
		record.setUid(uid);
		record.setPlayer("Arc1s");
		record.setType(LootSourceType.NPC);
		record.setSource("Zulrah");
		record.setAmount(1);
		queue.add(record, new java.util.TreeMap<>(), new java.util.TreeMap<>());
		return queue;
	}

	// ---- setting

	@Test
	public void publicLootIsOffByDefault()
	{
		assertFalse("public loot must be opt-in", defaults().publicLoot());
	}

	@Test
	public void settingIsEnglishAndExplainsThePublicPage() throws Exception
	{
		Method m = ClanSyncConfig.class.getMethod("publicLoot");
		ConfigItem item = m.getAnnotation(ConfigItem.class);
		assertEquals("publicLoot", item.keyName());
		assertEquals("Show my loot publicly on pvm-l1etuva.lt", item.name());
		assertTrue(item.description().startsWith("Off by default."));
		assertTrue(item.description().contains("pvm-l1etuva.lt/loot"));
		assertTrue(item.description().contains("personal code"));
		assertEquals("website", item.section());
		assertEquals(7, item.position());
	}

	// ---- loot upload carries public_loot

	@Test
	public void lootUploadCarriesPublicLootFalseByDefault()
	{
		LootBatch batch = new LootBatch();
		assertFalse(new Gson().toJson(batch).contains("public_loot"));
	}

	@Test
	public void lootUploadSendsTheSetting()
	{
		for (boolean value : new boolean[]{false, true})
		{
			requests.clear();
			bodies.clear();
			try
			{
				LootQueue queue = queueWith("drop-" + value);
				new LootSender(queue, uploader(200, "{\"status\":200,\"message\":\"ok\",\"data\":{}}", null),
					config("https://pvm-l1etuva.lt/api/plugin", "code", value)).sendAll();
			}
			catch (IOException e)
			{
				fail(e.getMessage());
			}
			assertEquals(1, requests.size());
			assertEquals("https://pvm-l1etuva.lt/api/plugin/loot", requests.get(0).url().toString());
			JsonObject json = new JsonParser().parse(bodies.get(0)).getAsJsonObject();
			assertTrue(json.has("public_loot"));
			assertTrue(json.get("public_loot").isJsonPrimitive() && json.get("public_loot").getAsJsonPrimitive().isBoolean());
			assertEquals(value, json.get("public_loot").getAsBoolean());
		}
	}

	@Test
	public void lootUploadUsesTheDefaultOffSetting()
	{
		try
		{
			LootQueue queue = queueWith("drop-default");
			ClanSyncConfig config = new ClanSyncConfig()
			{
				@Override
				public String endpoint()
				{
					return "https://pvm-l1etuva.lt/api/plugin";
				}

				@Override
				public String memberToken()
				{
					return "code";
				}

				@Override
				public boolean trackLoot()
				{
					return true;
				}
			};
			new LootSender(queue, uploader(200, "{\"status\":200,\"data\":{}}", null), config).sendAll();
		}
		catch (IOException e)
		{
			fail(e.getMessage());
		}
		assertEquals(1, bodies.size());
		assertTrue(bodies.get(0).contains("\"public_loot\":false"));
	}

	// ---- standalone visibility request

	@Test
	public void visibilityRequestMatchesTheWebsiteContract() throws IOException
	{
		for (boolean value : new boolean[]{true, false})
		{
			requests.clear();
			bodies.clear();
			SiteUploader.VisibilityResult result = uploader(200,
				"{\"status\":200,\"message\":\"ok\",\"data\":{\"public\":" + value + ",\"changed\":true}}", null)
				.setLootVisibility("https://pvm-l1etuva.lt/api/plugin", " code ", value);
			assertTrue(result.isSuccess());
			assertEquals(200, result.status);
			assertEquals(1, requests.size());
			Request request = requests.get(0);
			assertEquals("POST", request.method());
			assertEquals("https://pvm-l1etuva.lt/api/plugin/loot-visibility", request.url().toString());
			assertEquals("code", request.header(SiteUploader.MEMBER_HEADER));
			assertNull(request.header("Auth-Osrs"));
			assertEquals("RuneLite-ClanSyncLootTracker/2.5.7", request.header("User-Agent"));
			assertEquals("application/json; charset=utf-8", request.body().contentType().toString());
			assertEquals(value ? "{\"public\":true}" : "{\"public\":false}", bodies.get(0));
		}
	}

	@Test
	public void visibilityUrlIsResolvedFromAnyUserUrl()
	{
		String seg = SiteUploader.LOOT_VISIBILITY_SEGMENT;
		assertEquals("https://example.com/api/plugin/loot-visibility", SiteUploader.resolve("https://example.com/api/plugin", seg));
		assertEquals("https://example.com/api/plugin/loot-visibility", SiteUploader.resolve("https://example.com/api/plugin/loot", seg));
		assertEquals("https://example.com/api/plugin/loot-visibility", SiteUploader.resolve("https://example.com/api/plugin/clan-sync", seg));
		assertEquals("https://example.com/api/plugin/loot-visibility", SiteUploader.resolve(" https://example.com/api/plugin/ ", seg));
		assertEquals("https://example.com/api/plugin/loot", SiteUploader.resolve("https://example.com/api/plugin/loot-visibility", "loot"));
		assertNull(SiteUploader.resolve("not a url", seg));
	}

	@Test
	public void visibilityReadsRateLimitAndRefusalsWithoutRetrying()
	{
		try
		{
			SiteUploader.VisibilityResult limited = uploader(429, "{\"status\":429,\"message\":\"slow down\"}", "120")
				.setLootVisibility("https://pvm-l1etuva.lt/api/plugin", "code", true);
			assertEquals(429, limited.status);
			assertFalse(limited.isSuccess());
			assertEquals(Long.valueOf(120), limited.retryAfterSeconds);
			assertEquals(1, requests.size());

			requests.clear();
			SiteUploader.VisibilityResult refused = uploader(200,
				"{\"status\":403,\"message\":\"A personal plugin code is required.\",\"data\":{\"reason\":\"member_code_required\"}}", null)
				.setLootVisibility("https://pvm-l1etuva.lt/api/plugin", "code", true);
			assertEquals(403, refused.status);
			assertFalse(refused.isSuccess());
			assertEquals(1, requests.size());
		}
		catch (IOException e)
		{
			fail(e.getMessage());
		}
	}

	@Test
	public void visibilityNeedsHttpsAndAPersonalCode()
	{
		for (String[] bad : new String[][]{{null, "code"}, {"not a url", "code"}, {"http://example.com/api/plugin", "code"},
			{"https://example.com/api/plugin", " "}, {"https://example.com/api/plugin", null}})
		{
			try
			{
				uploader(200, "{\"status\":200}", null).setLootVisibility(bad[0], bad[1], true);
				fail("expected IOException for " + bad[0]);
			}
			catch (IOException expected)
			{
				// nothing sent
			}
		}
		assertTrue(requests.isEmpty());
	}

}
