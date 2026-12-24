package com.arc1s.clansync;

import java.awt.Image;
import java.awt.image.BufferedImage;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongSupplier;
import lombok.extern.slf4j.Slf4j;
import net.runelite.api.Client;
import net.runelite.api.FriendsChatManager;
import net.runelite.api.gameval.InterfaceID;
import net.runelite.api.widgets.Widget;
import net.runelite.client.ui.DrawManager;
import net.runelite.client.util.ImageUtil;
import net.runelite.client.util.Text;

/**
 * Takes one frame of the game view (the client canvas only, never the desktop) through
 * {@link DrawManager#requestNextFrameListener}, for events that may give clan points. Requests made in the same game
 * tick share one frame. Optionally hides private messages and friends chat for that single frame. The frame is
 * encoded to JPEG on the worker thread and kept in memory only ({@link DropScreenshots}).
 *
 * <p>{@link #request} and {@link #beforeRender} run on the client thread.</p>
 */
@Slf4j
class ScreenshotCapture
{
	private final Client client;
	private final DrawManager drawManager;
	private final ClanSyncConfig config;
	private final DropScreenshots shots;
	private final Executor worker;
	private final LongSupplier clock;
	/** Client thread only. */
	private final List<String> waiting = new ArrayList<>();
	private Hidden hidden;

	ScreenshotCapture(Client client, DrawManager drawManager, ClanSyncConfig config, DropScreenshots shots, Executor worker, LongSupplier clock)
	{
		this.client = client;
		this.drawManager = drawManager;
		this.config = config;
		this.shots = shots;
		this.worker = worker;
		this.clock = clock;
	}

	/** Client thread. Remembers the uids; the frame is taken right before the next render. */
	void request(List<String> uids)
	{
		if (!DropImageUploader.enabled(config) || uids == null || uids.isEmpty())
		{
			return;
		}
		waiting.addAll(uids);
	}

	/** Client thread, from {@code BeforeRender}: cheap unless a frame was requested. */
	void beforeRender()
	{
		// The frame that was taken with chat hidden has been drawn by now: show the chat again.
		Hidden previous = hidden;
		if (previous != null)
		{
			hidden = null;
			previous.restore();
		}
		if (waiting.isEmpty())
		{
			return;
		}
		List<String> uids = new ArrayList<>(waiting);
		waiting.clear();
		if (!DropImageUploader.enabled(config))
		{
			return;
		}
		DropScreenshots.Shot shot = shots.reserve(uids, clock.getAsLong());
		boolean hideChat = config.hidePrivateChatInScreenshot();
		Hidden hide = new Hidden(hideChat ? hidePrivateChat() : Collections.emptyList(), hideChat);
		hidden = hide;
		try
		{
			drawManager.requestNextFrameListener(image -> onFrame(image, shot, hide));
		}
		catch (RuntimeException e)
		{
			hidden = null;
			hide.restore();
			shots.fail(shot);
			throw e;
		}
	}

	/** Game thread, right after the frame was drawn. */
	private void onFrame(Image image, DropScreenshots.Shot shot, Hidden hide)
	{
		// If the chat was already shown again before this frame (a skipped frame), the frame may show private chat: drop it.
		boolean leaked = !hide.restore() && hide.chatHidden;
		if (leaked || image == null)
		{
			shots.fail(shot);
			return;
		}
		try
		{
			// Copy and encode off the game thread, like RuneLite's own screenshot plugin.
			worker.execute(() ->
			{
				try
				{
					BufferedImage frame = ImageUtil.bufferedImageFromImage(image);
					byte[] jpeg = ShotEncoder.encode(frame);
					if (jpeg == null)
					{
						shots.fail(shot);
					}
					else
					{
						shots.complete(shot, jpeg);
					}
				}
				catch (Exception | OutOfMemoryError e)
				{
					shots.fail(shot);
					log.debug("Screenshot encoding failed: {}", e.getClass().getSimpleName());
				}
			});
		}
		catch (RejectedExecutionException e)
		{
			shots.fail(shot);
		}
	}

	/** Shows anything still hidden (plugin stopping). Client thread. */
	void restoreNow()
	{
		Hidden h = hidden;
		hidden = null;
		waiting.clear();
		if (h != null)
		{
			h.restore();
		}
	}

	/**
	 * Hides the split private chat area and, in the chatbox, every line that is a private message or a friends chat
	 * message. Only widgets that were visible are hidden, so restoring never shows something the game had hidden.
	 */
	private List<Widget> hidePrivateChat()
	{
		List<Widget> changed = new ArrayList<>();
		try
		{
			hideIfShown(client.getWidget(InterfaceID.PmChat.CONTAINER), changed);
			Widget area = client.getWidget(InterfaceID.Chatbox.SCROLLAREA);
			if (area == null || area.isHidden())
			{
				return changed;
			}
			FriendsChatManager friendsChat = client.getFriendsChatManager();
			String channel = friendsChat == null ? null : friendsChat.getName();
			List<Widget> lines = new ArrayList<>();
			addAll(lines, area.getStaticChildren());
			addAll(lines, area.getDynamicChildren());
			// A chat line is several widgets on the same row (name, then message): hide the whole row.
			Map<Integer, List<Widget>> rows = new HashMap<>();
			Set<Integer> privateRows = new HashSet<>();
			for (Widget line : lines)
			{
				rows.computeIfAbsent(line.getOriginalY(), y -> new ArrayList<>()).add(line);
				if (ChatPrivacy.isPrivateOrFriendsChat(line.getText(), channel))
				{
					privateRows.add(line.getOriginalY());
				}
			}
			for (Integer y : privateRows)
			{
				for (Widget line : rows.get(y))
				{
					hideIfShown(line, changed);
				}
			}
		}
		catch (RuntimeException e)
		{
			log.debug("Hiding private chat for a screenshot failed", e);
		}
		return changed;
	}

	private static void addAll(List<Widget> out, Widget[] widgets)
	{
		if (widgets != null)
		{
			for (Widget widget : widgets)
			{
				if (widget != null)
				{
					out.add(widget);
				}
			}
		}
	}

	private static void hideIfShown(Widget widget, List<Widget> changed)
	{
		if (widget != null && !widget.isSelfHidden())
		{
			widget.setHidden(true);
			changed.add(widget);
		}
	}

	/** Widgets hidden for one frame. */
	private static final class Hidden
	{
		private final List<Widget> widgets;
		private final boolean chatHidden;
		private final AtomicBoolean restored = new AtomicBoolean();

		Hidden(List<Widget> widgets, boolean chatHidden)
		{
			this.widgets = widgets;
			this.chatHidden = chatHidden;
		}

		/** Shows the widgets again; true only for the first call. */
		boolean restore()
		{
			if (!restored.compareAndSet(false, true))
			{
				return false;
			}
			for (Widget widget : widgets)
			{
				try
				{
					widget.setHidden(false);
				}
				catch (RuntimeException e)
				{
					log.debug("Showing chat again failed", e);
				}
			}
			return true;
		}
	}

	/** Recognises private and friends chat lines by their visible text. Pure, so it can be tested. */
	static final class ChatPrivacy
	{
		private ChatPrivacy()
		{
		}

		/**
		 * True for "From Name: ..." / "To Name: ..." (private messages, also when not split), and for lines starting with
		 * "[Channel]" where Channel is the friends chat you are in. Clan, public and game messages are kept.
		 */
		static boolean isPrivateOrFriendsChat(String widgetText, String friendsChatName)
		{
			if (widgetText == null || widgetText.isEmpty())
			{
				return false;
			}
			String text = Text.removeTags(widgetText).replace('\u00A0', ' ').trim();
			if ((text.startsWith("From ") || text.startsWith("To ")) && text.indexOf(':') > 0)
			{
				return true;
			}
			if (friendsChatName != null && !friendsChatName.trim().isEmpty())
			{
				String channel = Text.removeTags(friendsChatName).replace('\u00A0', ' ').trim();
				return text.regionMatches(true, 0, "[" + channel + "]", 0, channel.length() + 2);
			}
			return false;
		}
	}
}
