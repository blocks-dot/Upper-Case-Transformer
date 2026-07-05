package com.mi465.plugins.uppercasetransformer;

import com.google.inject.Provides;
import javax.inject.Inject;
import lombok.extern.slf4j.Slf4j;
import net.runelite.api.ChatMessageType;
import net.runelite.api.Client;
import net.runelite.api.MessageNode;
import net.runelite.api.Player;
import net.runelite.api.WorldView;
import net.runelite.api.events.ChatMessage;
import net.runelite.api.events.CommandExecuted;
import net.runelite.client.config.ConfigManager;
import net.runelite.client.eventbus.Subscribe;
import net.runelite.client.plugins.Plugin;
import net.runelite.client.plugins.PluginDescriptor;

/**
 * Restores intended uppercase in player chat messages that OSRS displays in title case.
 * Supports public, clan/friends, and private chat; optional overhead replacement for public say only.
 */
@Slf4j
@PluginDescriptor(
	name = "Upper Case Transformer",
	description = "Restores intended all-caps player messages in public, clan, and private chat",
	tags = {"chat", "uppercase", "caps", "public", "clan", "private"}
)
public class UpperCaseTransformerPlugin extends Plugin
{
	private static final long DEBUG_MESSAGE_INTERVAL_NANOS = 1_000_000_000L;
	/** Game client ticks for overhead text (150 = 3 seconds, matches normal player chat overhead). */
	private static final int OVERHEAD_CYCLE_TICKS = 150;
	private static final int MIN_WORDS_FOR_TRANSFORM = 2;
	private static final String CHAT_TAG_PATTERN = "<[^>]*>";
	private static final String CMD_DEBUG = "uctdebug";
	private static final String CMD_DEBUG_ALT = "uppercasedebug";
	private static final char COMMAND_INDICATOR = '!';
	/** Hex color for debug chat lines (cyan). */
	private static final String DEBUG_COLOR = "00bfff";
	/** Colored prefix for debug lines (cyan); zero-width space so [ isn't stripped. */
	@Inject
	private Client client;

	@Inject
	private UpperCaseTransformerConfig config;

	private boolean debugChatTypesEnabled;
	private long lastDebugMessageNanos;
	private String lastDebugType = "";

	@Override
	protected void startUp() throws Exception
	{
		log.debug("Upper Case Transformer started");
	}

	@Override
	protected void shutDown() throws Exception
	{
		log.debug("Upper Case Transformer stopped");
	}

	@Subscribe
	public void onChatMessage(ChatMessage chatMessage)
	{
		if (!shouldHandleType(chatMessage.getType()))
		{
			return;
		}
		if (!isPlayerMessage(chatMessage))
		{
			return;
		}
		String message = chatMessage.getMessage();
		if (isCommandIndicatorMessage(message))
		{
			return;
		}
		DetectionResult detection = looksLikeUppercaseWasTitleCased(message);

		if (debugChatTypesEnabled)
		{
			sendDebugDecisionMessage(chatMessage, detection);
		}

		if (!detection.shouldTransform)
		{
			return;
		}

		String transformed = detection.singleWord
			? upperCaseSingleWordOutsideTags(message)
			: upperCaseTitleCaseWordsOutsideTagsIfChanged(message);
		if (transformed == null)
		{
			return;
		}

		MessageNode messageNode = chatMessage.getMessageNode();
		if (messageNode != null)
		{
			messageNode.setValue(transformed);
		}
		chatMessage.setMessage(transformed);
		client.refreshChat();

		// Only replace overhead for public chat (when the game already shows say overhead)
		if (config.transformOverhead() && isPublicChatType(chatMessage.getType()))
		{
			setOverheadTextForSender(chatMessage.getName(), transformed);
		}
	}

	@Subscribe
	public void onCommandExecuted(CommandExecuted commandExecuted)
	{
		String command = commandExecuted.getCommand();
		if (command == null)
		{
			return;
		}

		if (!command.equalsIgnoreCase(CMD_DEBUG) && !command.equalsIgnoreCase(CMD_DEBUG_ALT))
		{
			return;
		}

		String[] args = commandExecuted.getArguments();
		if (args == null || args.length == 0)
		{
			debugChatTypesEnabled = !debugChatTypesEnabled;
		}
		else if (args[0].equalsIgnoreCase("on"))
		{
			debugChatTypesEnabled = true;
		}
		else if (args[0].equalsIgnoreCase("off"))
		{
			debugChatTypesEnabled = false;
		}
		else
		{
			sendGameMessage("[UCT] Usage: ::" + CMD_DEBUG + " [on|off]");
			return;
		}

		sendGameMessage("UCT Debug - " + "<col=" + DEBUG_COLOR + ">Chat types " + (debugChatTypesEnabled ? "enabled" : "disabled") + "</col>");
	}

	private void sendGameMessage(String message)
	{
		client.addChatMessage(ChatMessageType.GAMEMESSAGE, "", message, null);
	}

	@Provides
	UpperCaseTransformerConfig provideConfig(ConfigManager configManager)
	{
		return configManager.getConfig(UpperCaseTransformerConfig.class);
	}

	private void setOverheadTextForSender(String senderName, String transformedMessage)
	{
		if (senderName == null || transformedMessage == null)
		{
			return;
		}

		String plain = stripChatTags(transformedMessage);
		if (plain.isEmpty())
		{
			return;
		}

		// Use the local player's WorldView when available so we find players in the same instance
		// (e.g. on a ship). Otherwise the sender is not in getTopLevelWorldView() and overhead is never set.
		WorldView worldView = null;
		Player localPlayer = client.getLocalPlayer();
		if (localPlayer != null && localPlayer.getWorldView() != null)
		{
			worldView = localPlayer.getWorldView();
		}
		if (worldView == null)
		{
			worldView = client.getTopLevelWorldView();
		}
		if (worldView == null)
		{
			return;
		}
		for (Player player : worldView.players())
		{
			if (senderName.equals(player.getName()))
			{
				player.setOverheadText(plain);
				player.setOverheadCycle(OVERHEAD_CYCLE_TICKS);
				break;
			}
		}
	}

	private static String stripChatTags(String s)
	{
		return s == null ? "" : s.replaceAll(CHAT_TAG_PATTERN, "").trim();
	}

	private static boolean isCommandIndicatorMessage(String message)
	{
		if (message == null || message.isEmpty())
		{
			return false;
		}

		boolean inTag = false;
		for (int i = 0; i < message.length(); i++)
		{
			char ch = message.charAt(i);
			if (ch == '<')
			{
				inTag = true;
				continue;
			}
			if (ch == '>')
			{
				inTag = false;
				continue;
			}
			if (inTag || Character.isWhitespace(ch))
			{
				continue;
			}
			return ch == COMMAND_INDICATOR;
		}
		return false;
	}

	private boolean shouldHandleType(ChatMessageType type)
	{
		if (type == null)
		{
			return false;
		}

		if (config.transformPublic() && isPublicChatTypeOrMod(type))
		{
			return true;
		}
		if (config.transformClan() && isClanChatType(type))
		{
			return true;
		}
		return config.transformPrivate() && type.name().contains("PRIVATECHAT");
	}

	private static boolean isPublicChatTypeOrMod(ChatMessageType type)
	{
		return type == ChatMessageType.PUBLICCHAT
			|| type == ChatMessageType.MODCHAT
			|| type == ChatMessageType.AUTOTYPER
			|| type == ChatMessageType.MODAUTOTYPER;
	}

	private static boolean isClanChatType(ChatMessageType type)
	{
		return type == ChatMessageType.CLAN_CHAT
			|| type == ChatMessageType.CLAN_GUEST_CHAT
			|| type == ChatMessageType.FRIENDSCHAT
			|| type == ChatMessageType.CLAN_GIM_CHAT;
	}

	private static boolean isPublicChatType(ChatMessageType type)
	{
		return type == ChatMessageType.PUBLICCHAT;
	}

	private boolean isPlayerMessage(ChatMessage chatMessage)
	{
		String name = chatMessage.getName();
		if (name == null)
		{
			return false;
		}

		for (int i = 0; i < name.length(); i++)
		{
			if (!Character.isWhitespace(name.charAt(i)))
			{
				return true;
			}
		}
		return false;
	}

	private void sendDebugTypeMessage(ChatMessage chatMessage)
	{
		String typeName = chatMessage.getType() == null ? "UNKNOWN" : chatMessage.getType().name();
		long now = System.nanoTime();
		if (typeName.equals(lastDebugType) && (now - lastDebugMessageNanos) < DEBUG_MESSAGE_INTERVAL_NANOS)
		{
			return;
		}

		lastDebugType = typeName;
		lastDebugMessageNanos = now;
		sendGameMessage("UCT Debug - " + "<col=" + DEBUG_COLOR + ">" + typeName + " - name=" + chatMessage.getName() + "</col>");
	}

	private void sendDebugDecisionMessage(ChatMessage chatMessage, DetectionResult detection)
	{
		String typeName = chatMessage.getType() == null ? "UNKNOWN" : chatMessage.getType().name();
		long now = System.nanoTime();
		if (typeName.equals(lastDebugType) && (now - lastDebugMessageNanos) < DEBUG_MESSAGE_INTERVAL_NANOS)
		{
			return;
		}

		lastDebugType = typeName;
		lastDebugMessageNanos = now;
		sendGameMessage("UCT Debug - " + "<col=" + DEBUG_COLOR + ">" + chatMessage.getName() + " - " + detection.reason + "</col>");
	}

	private static final class DetectionResult
	{
		final boolean shouldTransform;
		final String reason;
		/** True when the message is a single word and should be fully uppercased. */
		final boolean singleWord;

		DetectionResult(boolean shouldTransform, String reason, boolean singleWord)
		{
			this.shouldTransform = shouldTransform;
			this.reason = reason;
			this.singleWord = singleWord;
		}
	}

	private DetectionResult looksLikeUppercaseWasTitleCased(String message)
	{
		if (message == null || message.isEmpty())
		{
			return new DetectionResult(false, "skip: empty", false);
		}

		int[] titleCaseWords = {0};
		int[] allCapsWords = {0};
		int alphabeticWords = 0;

		boolean inTag = false;
		boolean tokenHasLetters = false;
		boolean tokenStartsUpper = false;
		boolean tokenRestLower = true;
		boolean tokenAllCaps = true;
		int tokenLetterCount = 0;

		boolean firstWordWasTitleCase = false;
		boolean firstWordWasAllCaps = false;
		boolean secondWordStartsLower = false;

		for (int idx = 0; idx < message.length(); idx++)
		{
			char ch = message.charAt(idx);
			if (ch == '<')
			{
				inTag = true;
				continue;
			}
			if (ch == '>')
			{
				inTag = false;
				continue;
			}
			if (inTag)
			{
				continue;
			}

			if (Character.isWhitespace(ch))
			{
				if (tokenHasLetters)
				{
					boolean isTitleCase = tokenLetterCount > 1 && tokenStartsUpper && tokenRestLower;
					boolean isAllCaps = tokenLetterCount >= 1 && tokenAllCaps;
					applyWordCounts(isTitleCase, isAllCaps, alphabeticWords,
						firstWordWasTitleCase, firstWordWasAllCaps, secondWordStartsLower,
						titleCaseWords, allCapsWords);
					alphabeticWords++;
					if (alphabeticWords == 1)
					{
						firstWordWasTitleCase = isTitleCase;
						firstWordWasAllCaps = isAllCaps;
					}
				}

				tokenHasLetters = false;
				tokenStartsUpper = false;
				tokenRestLower = true;
				tokenAllCaps = true;
				tokenLetterCount = 0;
				continue;
			}

			if (!Character.isLetter(ch))
			{
				continue;
			}

			if (!tokenHasLetters)
			{
				tokenHasLetters = true;
				tokenStartsUpper = Character.isUpperCase(ch);
				tokenRestLower = true;
				tokenAllCaps = Character.isUpperCase(ch);
				tokenLetterCount = 1;
				if (alphabeticWords == 1)
				{
					secondWordStartsLower = Character.isLowerCase(ch);
				}
				continue;
			}

			tokenLetterCount++;
			if (!Character.isLowerCase(ch))
			{
				tokenRestLower = false;
			}
			if (!Character.isUpperCase(ch))
			{
				tokenAllCaps = false;
			}
		}

		if (tokenHasLetters)
		{
			boolean isTitleCase = tokenLetterCount > 1 && tokenStartsUpper && tokenRestLower;
			boolean isAllCaps = tokenLetterCount >= 1 && tokenAllCaps;
			applyWordCounts(isTitleCase, isAllCaps, alphabeticWords,
				firstWordWasTitleCase, firstWordWasAllCaps, secondWordStartsLower,
				titleCaseWords, allCapsWords);
			alphabeticWords++;
			if (alphabeticWords == 1)
			{
				firstWordWasTitleCase = isTitleCase;
				firstWordWasAllCaps = isAllCaps;
			}
		}

		if (alphabeticWords < MIN_WORDS_FOR_TRANSFORM)
		{
			if (alphabeticWords == 1 && config.capitalizeSingleWord())
			{
				return new DetectionResult(true, "transform: single word (1 word)", true);
			}
			return new DetectionResult(false, "skip: < " + MIN_WORDS_FOR_TRANSFORM + " words (" + alphabeticWords + ")", false);
		}

		int total = titleCaseWords[0] + allCapsWords[0];
		if (total < 1)
		{
			return new DetectionResult(false, "skip: no title-case or all-caps words (" + alphabeticWords + " words)", false);
		}

		return new DetectionResult(true, "transform: " + titleCaseWords[0] + " title-case, " + allCapsWords[0] + " all-caps (" + alphabeticWords + " words)", false);
	}

	private static void applyWordCounts(boolean isTitleCase, boolean isAllCaps, int alphabeticWordsSoFar,
		boolean firstWordWasTitleCase, boolean firstWordWasAllCaps, boolean secondWordStartsLower,
		int[] titleCaseWords, int[] allCapsWords)
	{
		if (alphabeticWordsSoFar == 0)
		{
			return;
		}
		if (alphabeticWordsSoFar == 1)
		{
			if (!(firstWordWasTitleCase && secondWordStartsLower))
			{
				if (firstWordWasTitleCase)
				{
					titleCaseWords[0]++;
				}
				if (firstWordWasAllCaps)
				{
					allCapsWords[0]++;
				}
			}
		}
		if (isTitleCase)
		{
			titleCaseWords[0]++;
		}
		if (isAllCaps)
		{
			allCapsWords[0]++;
		}
	}

	/**
	 * Uppercases the first (and only) alphabetic word, ignoring tag contents.
	 * Used when "Capitalize single-word messages" is enabled.
	 * @return the string with the first word uppercased, or null if no change
	 */
	private String upperCaseSingleWordOutsideTags(String input)
	{
		if (input == null || input.isEmpty())
		{
			return null;
		}
		StringBuilder out = new StringBuilder(input);
		boolean inTag = false;
		int i = 0;
		while (i < out.length())
		{
			char ch = out.charAt(i);
			if (ch == '<')
			{
				inTag = true;
				i++;
				continue;
			}
			if (ch == '>')
			{
				inTag = false;
				i++;
				continue;
			}
			if (inTag || !Character.isLetter(ch))
			{
				i++;
				continue;
			}
			int start = i;
			while (i < out.length() && Character.isLetter(out.charAt(i)))
			{
				i++;
			}
			boolean changed = false;
			for (int j = start; j < i; j++)
			{
				char current = out.charAt(j);
				char upper = Character.toUpperCase(current);
				if (upper != current)
				{
					out.setCharAt(j, upper);
					changed = true;
				}
			}
			return changed ? out.toString() : null;
		}
		return null;
	}

	private String upperCaseTitleCaseWordsOutsideTagsIfChanged(String input)
	{
		StringBuilder out = new StringBuilder(input);
		boolean inTag = false;
		boolean changed = false;
		int wordIndex = 0;
		int i = 0;
		while (i < out.length())
		{
			char ch = out.charAt(i);
			if (ch == '<')
			{
				inTag = true;
				i++;
				continue;
			}

			if (ch == '>')
			{
				inTag = false;
				i++;
				continue;
			}

			if (inTag)
			{
				i++;
				continue;
			}

			if (!Character.isLetter(ch))
			{
				i++;
				continue;
			}

			int start = i;
			int letters = 0;
			boolean startsUpper = false;
			boolean restLower = true;
			while (i < out.length() && Character.isLetter(out.charAt(i)))
			{
				char letter = out.charAt(i);
				if (letters == 0)
				{
					startsUpper = Character.isUpperCase(letter);
				}
				else if (!Character.isLowerCase(letter))
				{
					restLower = false;
				}

				letters++;
				i++;
			}

			boolean isTitleCase = letters > 1 && startsUpper && restLower;
			boolean skipFirstWordRule = wordIndex == 0 && isTitleCase && nextWordStartsLower(out, i);

			if (isTitleCase && !skipFirstWordRule)
			{
				for (int j = start; j < i; j++)
				{
					char current = out.charAt(j);
					char upper = Character.toUpperCase(current);
					if (upper != current)
					{
						out.setCharAt(j, upper);
						changed = true;
					}
				}
			}

			wordIndex++;
		}

		return changed ? out.toString() : null;
	}

	/**
	 * Returns true if the next word (after position end) starts with a lowercase letter.
	 * Skips tags and whitespace.
	 */
	private static boolean nextWordStartsLower(StringBuilder s, int end)
	{
		int idx = end;
		while (idx < s.length())
		{
			char c = s.charAt(idx);
			if (c == '<')
			{
				idx++;
				while (idx < s.length() && s.charAt(idx) != '>')
				{
					idx++;
				}
				idx++;
				continue;
			}
			if (Character.isWhitespace(c) || !Character.isLetter(c))
			{
				idx++;
				continue;
			}
			return Character.isLowerCase(c);
		}
		return false;
	}
}
