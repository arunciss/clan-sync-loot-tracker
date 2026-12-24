package com.arc1s.clansync;

import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.regex.Pattern;
import java.text.Normalizer;
import okhttp3.HttpUrl;
import okhttp3.MediaType;
import okhttp3.MultipartBody;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * Sends JSON to the website address the user entered. Only the user's own personal code is sent as authentication.
 */
public class SiteUploader
{
	/** The user's personal plugin code, issued by their clan website. */
	static final String MEMBER_HEADER = "Auth-Member";
	/** Plugin version sent in the User-Agent; raise it with every Plugin Hub update. */
	static final String VERSION = "2.5.7";
	static final String ROSTER_SEGMENT = "clan-sync";
	static final String LOOT_SEGMENT = "loot";
	/** Screenshot of a queued drop or milestone (website 2026-12 and newer). */
	static final String LOOT_IMAGE_SEGMENT = "loot-image";
	/** Public loot visibility switch (website 2026-12 and newer): POST {"public": true|false}, personal code only. */
	static final String LOOT_VISIBILITY_SEGMENT = "loot-visibility";
	private static final MediaType JPEG = MediaType.parse("image/jpeg");
	private static final MediaType JSON = MediaType.parse("application/json; charset=utf-8");

	private final OkHttpClient httpClient;
	private final Gson gson;

	public SiteUploader(OkHttpClient httpClient, Gson gson)
	{
		this.httpClient = httpClient;
		this.gson = gson;
	}

	/**
	 * Posts the payload and returns the website's reply. Throws when the upload was not accepted;
	 * {@link RejectedException} when the website refused the personal code itself.
	 */
	public Reply post(String url, String memberToken, Object payload) throws IOException
	{
		HttpUrl parsed = HttpUrl.parse(url == null ? "" : url.trim());
		if (parsed == null)
		{
			throw new IOException("Invalid website URL: " + url);
		}
		// The personal code travels in a header, so plain http is only acceptable for local development.
		if (!parsed.isHttps() && !isLocal(parsed.host()))
		{
			throw new IOException("Website URL must start with https://");
		}
		if (memberToken == null || memberToken.trim().isEmpty())
		{
			throw new IOException("Enter your personal code in the plugin settings");
		}

		Request request = new Request.Builder()
			.url(parsed)
			.header("User-Agent", "RuneLite-ClanSyncLootTracker/" + VERSION)
			.header(MEMBER_HEADER, memberToken.trim())
			.post(RequestBody.create(JSON, gson.toJson(payload)))
			.build();

		try (Response response = httpClient.newCall(request).execute())
		{
			ResponseBody body = response.body();
			String text = body == null ? "" : body.string();
			// The site reports some failures (for example a wrong code) as HTTP 200 with the real status in the JSON body.
			ApiStatus api = parse(text);
			// Only the site's own JSON answer counts as a refusal; a 403 page from a firewall or CDN is a normal failure.
			if (api != null && (isAuthFailure(response.code()) || isAuthFailure(api.status)))
			{
				throw new RejectedException("Website refused access" + describe(text), api.reason());
			}
			Long retryAfter = FailureBudget.parseRetryAfter(response.header("Retry-After"));
			if (!response.isSuccessful())
			{
				throw new HttpException("Website responded with HTTP " + response.code() + describe(text), response.code(), retryAfter);
			}
			if (api == null || api.status < 200 || api.status >= 300)
			{
				int status = api == null ? response.code() : api.status;
				throw new HttpException(api == null ? "Website did not return a JSON status" : "Website rejected the data" + describe(text), status, retryAfter);
			}
			return new Reply(ascii(api.message).trim(), api.flag("skipped"), api.flag("skillEvents"), api.flag("killCounts"), api.queued());
		}
	}

	/**
	 * Uploads one screenshot for a queued event: multipart {@code token} + {@code file} (JPEG), authenticated with the
	 * personal code like every other upload. Never throws for an HTTP answer; returns the effective status (the JSON
	 * status when the site answers HTTP 200 with an error inside). Throws only for transport errors or bad settings.
	 * Neither the token nor the personal code is ever put into an exception message or a log line.
	 */
	public ImageResult uploadImage(String url, String memberToken, String uploadToken, byte[] jpeg) throws IOException
	{
		HttpUrl parsed = HttpUrl.parse(url == null ? "" : url.trim());
		if (parsed == null)
		{
			throw new IOException("Invalid website URL");
		}
		if (!parsed.isHttps() && !isLocal(parsed.host()))
		{
			throw new IOException("Website URL must start with https://");
		}
		if (memberToken == null || memberToken.trim().isEmpty())
		{
			throw new IOException("Enter your personal code in the plugin settings");
		}
		if (!isUploadToken(uploadToken) || jpeg == null || jpeg.length == 0 || jpeg.length > ShotEncoder.MAX_BYTES)
		{
			throw new IOException("Nothing valid to upload");
		}
		RequestBody body = new MultipartBody.Builder()
			.setType(MultipartBody.FORM)
			.addFormDataPart("token", uploadToken)
			.addFormDataPart("file", "screenshot.jpg", RequestBody.create(JPEG, jpeg))
			.build();
		Request request = new Request.Builder()
			.url(parsed)
			.header("User-Agent", "RuneLite-ClanSyncLootTracker/" + VERSION)
			.header(MEMBER_HEADER, memberToken.trim())
			.post(body)
			.build();
		try (Response response = httpClient.newCall(request).execute())
		{
			ResponseBody responseBody = response.body();
			String text = responseBody == null ? "" : responseBody.string();
			ApiStatus api = parse(text);
			int status = !response.isSuccessful() ? response.code() : (api == null ? 502 : api.status);
			Long retryAfter = FailureBudget.parseRetryAfter(response.header("Retry-After"));
			if (retryAfter == null && api != null)
			{
				retryAfter = api.number("retry_after");
			}
			return new ImageResult(status, api == null ? null : api.reason(), retryAfter);
		}
	}

	/** The body of the public loot visibility request: exactly {@code {"public":true}} or {@code {"public":false}}. */
	static String visibilityBody(boolean isPublic)
	{
		return isPublic ? "{\"public\":true}" : "{\"public\":false}";
	}

	/**
	 * Tells the website whether the player's loot may be shown on its public loot comparison page. One request, never
	 * retried: the same choice also travels as {@code public_loot} with the next loot upload. Never throws for an HTTP
	 * answer; returns the effective status (the JSON status when the site answers HTTP 200 with an error inside).
	 * Throws only for transport errors or bad settings. The personal code is never put into an exception or a log line.
	 */
	public VisibilityResult setLootVisibility(String endpoint, String memberToken, boolean isPublic) throws IOException
	{
		String url = resolve(endpoint, LOOT_VISIBILITY_SEGMENT);
		HttpUrl parsed = url == null ? null : HttpUrl.parse(url);
		if (parsed == null)
		{
			throw new IOException("Invalid website URL");
		}
		if (!parsed.isHttps() && !isLocal(parsed.host()))
		{
			throw new IOException("Website URL must start with https://");
		}
		if (memberToken == null || memberToken.trim().isEmpty())
		{
			throw new IOException("Enter your personal code in the plugin settings");
		}
		Request request = new Request.Builder()
			.url(parsed)
			.header("User-Agent", "RuneLite-ClanSyncLootTracker/" + VERSION)
			.header(MEMBER_HEADER, memberToken.trim())
			.post(RequestBody.create(JSON, visibilityBody(isPublic)))
			.build();
		try (Response response = httpClient.newCall(request).execute())
		{
			ResponseBody responseBody = response.body();
			String text = responseBody == null ? "" : responseBody.string();
			ApiStatus api = parse(text);
			int status = !response.isSuccessful() ? response.code() : (api == null ? 502 : api.status);
			Long retryAfter = FailureBudget.parseRetryAfter(response.header("Retry-After"));
			if (retryAfter == null && api != null)
			{
				retryAfter = api.number("retry_after");
			}
			return new VisibilityResult(status, api == null ? null : api.reason(), retryAfter);
		}
	}

	/** The website's answer to a public loot visibility change. */
	static final class VisibilityResult
	{
		final int status;
		final String reason;
		final Long retryAfterSeconds;

		VisibilityResult(int status, String reason, Long retryAfterSeconds)
		{
			this.status = status;
			this.reason = reason;
			this.retryAfterSeconds = retryAfterSeconds;
		}

		boolean isSuccess()
		{
			return status >= 200 && status < 300;
		}
	}

	/** The website's upload tokens are 64 lowercase hex characters. */
	static boolean isUploadToken(String token)
	{
		return token != null && UPLOAD_TOKEN.matcher(token).matches();
	}

	private static final Pattern UPLOAD_TOKEN = Pattern.compile("[0-9a-f]{64}");

	/** The website's answer to a screenshot upload. */
	static final class ImageResult
	{
		final int status;
		final String reason;
		final Long retryAfterSeconds;

		ImageResult(int status, String reason, Long retryAfterSeconds)
		{
			this.status = status;
			this.reason = reason;
			this.retryAfterSeconds = retryAfterSeconds;
		}

		boolean isSuccess()
		{
			return status >= 200 && status < 300;
		}

		/** Rate limited or briefly unavailable: worth one more try after Retry-After. */
		boolean isRetryable()
		{
			return status == 429 || status == 503;
		}
	}

	/**
	 * One event the website put into its approval queue from the last loot upload (sites from 2026-12 on, and only when
	 * the plugin asked with {@code imageUpload}). {@code uploadToken} is single use; it is never logged.
	 */
	static final class Queued
	{
		final String uid;
		final String kind;
		final Integer itemId;
		final boolean needsImage;
		final String uploadToken;
		final int expiresInSeconds;

		Queued(String uid, String kind, Integer itemId, boolean needsImage, String uploadToken, int expiresInSeconds)
		{
			this.uid = uid;
			this.kind = kind;
			this.itemId = itemId;
			this.needsImage = needsImage;
			this.uploadToken = uploadToken;
			this.expiresInSeconds = expiresInSeconds;
		}

		/** Asked for a screenshot and carries a well-formed token. */
		boolean wantsImage()
		{
			return needsImage && isUploadToken(uploadToken) && uid != null && !uid.isEmpty();
		}

		@Override
		public String toString()
		{
			// Deliberately without the token.
			return "Queued{" + kind + ", needsImage=" + needsImage + "}";
		}
	}

	/**
	 * The address of one upload type under the user's API URL. Accepts the base ("https://site/api/plugin")
	 * as well as a full upload address ("https://site/api/plugin/clan-sync" or ".../loot"), whose last
	 * segment is then replaced. Returns null when the URL cannot be parsed.
	 */
	public static String resolve(String base, String segment)
	{
		HttpUrl url = HttpUrl.parse(base == null ? "" : base.trim());
		if (url == null)
		{
			return null;
		}
		HttpUrl.Builder builder = url.newBuilder().query(null).fragment(null);
		int last = url.pathSize() - 1;
		String lastSegment = url.pathSegments().get(last);
		if (lastSegment.isEmpty() || lastSegment.equals(ROSTER_SEGMENT) || lastSegment.equals(LOOT_SEGMENT) || lastSegment.equals(LOOT_IMAGE_SEGMENT) || lastSegment.equals(LOOT_VISIBILITY_SEGMENT))
		{
			builder.setPathSegment(last, segment);
		}
		else
		{
			builder.addPathSegment(segment);
		}
		return builder.build().toString();
	}

	/**
	 * The site's reason for an error response: the JSON "message", or the start of the raw body
	 * (a firewall or CDN page). Empty when there is nothing useful.
	 */
	private String describe(String body)
	{
		ApiStatus api = parse(body);
		String reason = ascii(api != null && api.message != null ? api.message : body.replaceAll("<[^>]*>", " ")).replaceAll("\\s+", " ").trim();
		if (reason.isEmpty())
		{
			return "";
		}
		return ": " + (reason.length() > 150 ? reason.substring(0, 150) + "..." : reason);
	}

	private static boolean isAuthFailure(int status)
	{
		return status == 401 || status == 403;
	}

	/**
	 * The RuneScape fonts RuneLite uses have no letters beyond ASCII, so text from the website (which may be
	 * Lithuanian) is shown without accents: "s" with a caron becomes "s", anything else unknown becomes "?".
	 */
	static String ascii(String text)
	{
		if (text == null)
		{
			return "";
		}
		String plain = Normalizer.normalize(text, Normalizer.Form.NFD).replaceAll("\\p{M}+", "");
		StringBuilder out = new StringBuilder(plain.length());
		for (char c : plain.toCharArray())
		{
			if (c == '\u00A0' || Character.isWhitespace(c))
			{
				out.append(' ');
			}
			else if (c >= 0x20 && c < 0x7F)
			{
				out.append(c);
			}
			else if (c == '\u2013' || c == '\u2014')
			{
				out.append('-');
			}
			else if (c == '\u201C' || c == '\u201D' || c == '\u201E')
			{
				out.append('"');
			}
			else if (c == '\u2018' || c == '\u2019')
			{
				out.append('\'');
			}
			else if (!Character.isLowSurrogate(c))
			{
				out.append('?');
			}
		}
		return out.toString();
	}

	/**
	 * The website refused the personal code (HTTP 401/403): wrong, revoked, or the member left the clan.
	 * Retrying with the same code cannot succeed.
	 */
	/**
	 * The website answered with a non-success HTTP or JSON status (not an auth refusal).
	 * Carries the status and any Retry-After so the failure budget can back off or stop.
	 */
	static class HttpException extends IOException
	{
		private final int status;
		private final Long retryAfterSeconds;

		HttpException(String message, int status, Long retryAfterSeconds)
		{
			super(message);
			this.status = status;
			this.retryAfterSeconds = retryAfterSeconds;
		}

		int getStatus()
		{
			return status;
		}

		Long getRetryAfterSeconds()
		{
			return retryAfterSeconds;
		}
	}

	static class RejectedException extends IOException
	{
		private final String reason;

		RejectedException(String message, String reason)
		{
			super(message);
			this.reason = reason;
		}

		/** The website's machine-readable reason, e.g. "rsn_mismatch", "invalid", "revoked", "inactive"; may be null. */
		String getReason()
		{
			return reason;
		}

		/** The code is valid but belongs to another character than the one the data is about. */
		boolean isNameMismatch()
		{
			return "rsn_mismatch".equals(reason);
		}
	}

	/** An accepted upload: the website's message, and whether it skipped the upload as not needed. */
	static class Reply
	{
		final String message;
		final boolean skipped;
		// The site stored (or knowingly ignored) the batch's skill events; older sites leave this false.
		final boolean skillEvents;
		/** The site stored (or knowingly ignored) the batch's kill count reports; older sites leave this false. */
		final boolean killCounts;
		/** Events the site queued for approval from this batch; empty for older sites or when no screenshot was offered. */
		final List<Queued> queued;

		Reply(String message, boolean skipped, boolean skillEvents, boolean killCounts)
		{
			this(message, skipped, skillEvents, killCounts, Collections.emptyList());
		}

		Reply(String message, boolean skipped, boolean skillEvents, boolean killCounts, List<Queued> queued)
		{
			this.message = message;
			this.skipped = skipped;
			this.skillEvents = skillEvents;
			this.killCounts = killCounts;
			this.queued = queued == null ? Collections.emptyList() : queued;
		}
	}

	private static boolean hasText(String value)
	{
		return value != null && !value.trim().isEmpty();
	}

	private ApiStatus parse(String body)
	{
		try
		{
			return gson.fromJson(body, ApiStatus.class);
		}
		catch (JsonParseException | IllegalStateException e)
		{
			return null;
		}
	}

	private static class ApiStatus
	{
		private int status;
		private String message;
		// An object or, from some PHP responses, an empty array: read loosely.
		private JsonElement data;

		private JsonObject object()
		{
			return data != null && data.isJsonObject() ? data.getAsJsonObject() : null;
		}

		String reason()
		{
			JsonObject object = object();
			JsonElement value = object == null ? null : object.get("reason");
			return value != null && value.isJsonPrimitive() ? value.getAsString() : null;
		}

		Long number(String name)
		{
			JsonObject object = object();
			JsonElement value = object == null ? null : object.get(name);
			try
			{
				return value != null && value.isJsonPrimitive() && value.getAsJsonPrimitive().isNumber() ? value.getAsLong() : null;
			}
			catch (NumberFormatException e)
			{
				return null;
			}
		}

		/** {@code data.queued}, read loosely: anything malformed is skipped. */
		List<Queued> queued()
		{
			JsonObject object = object();
			JsonElement list = object == null ? null : object.get("queued");
			if (list == null || !list.isJsonArray())
			{
				return Collections.emptyList();
			}
			List<Queued> out = new ArrayList<>();
			for (JsonElement element : list.getAsJsonArray())
			{
				if (!element.isJsonObject())
				{
					continue;
				}
				JsonObject entry = element.getAsJsonObject();
				String uid = string(entry, "uid");
				if (uid == null)
				{
					continue;
				}
				JsonElement item = entry.get("item_id");
				Integer itemId = item != null && item.isJsonPrimitive() && item.getAsJsonPrimitive().isNumber() ? item.getAsInt() : null;
				JsonElement needs = entry.get("needs_image");
				boolean needsImage = needs != null && needs.isJsonPrimitive() && needs.getAsJsonPrimitive().isBoolean() && needs.getAsBoolean();
				JsonElement expires = entry.get("expires_in");
				int expiresIn = expires != null && expires.isJsonPrimitive() && expires.getAsJsonPrimitive().isNumber() ? expires.getAsInt() : 900;
				out.add(new Queued(uid, string(entry, "kind"), itemId, needsImage, string(entry, "upload_token"), expiresIn));
			}
			return out;
		}

		private static String string(JsonObject object, String name)
		{
			JsonElement value = object.get(name);
			return value != null && value.isJsonPrimitive() && value.getAsJsonPrimitive().isString() ? value.getAsString() : null;
		}

		boolean flag(String name)
		{
			JsonObject object = object();
			JsonElement value = object == null ? null : object.get(name);
			return value != null && value.isJsonPrimitive() && value.getAsJsonPrimitive().isBoolean() && value.getAsBoolean();
		}
	}

	static boolean isLocal(String host)
	{
		return host.equals("localhost") || host.equals("127.0.0.1") || host.endsWith(".test") || host.endsWith(".localhost");
	}
}
