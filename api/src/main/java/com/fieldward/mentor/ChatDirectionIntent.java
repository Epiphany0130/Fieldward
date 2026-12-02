package com.fieldward.mentor;

import java.util.Locale;
import java.util.regex.Pattern;

/** An affirmative request may open a comparison. Questions and suggestions stay in ordinary chat. */
record ChatDirectionIntent(String from, String target, boolean explicitDirection) {
    private static final Pattern SWITCH = Pattern.compile(
        "^(?:我(?:现在)?(?:想要?|打算|准备|决定|要)|请(?:帮我)?|帮我)?(?:把(?:我的)?(?:求职|职业)?方向)?"
        + "(?:从(.{1,48}?))?(?:切换|更换|换|转|改)(?:个|一个)?((?:求职|职业)?方向)?"
        + "(?:到|成|为|向|做)?([^，,。！？!?；;\\n]{0,64}?)[。！!]?$");
    private static final Pattern CONSULTATION = Pattern.compile("咨询|资询|建议|推荐|考虑|如果|假如|假设|要不要|是否|能否|可以吗|怎么样|如何|[吗呢？?]|(?:不想|不要|不打算)");
    static ChatDirectionIntent parse(String message) {
        if (message == null || CONSULTATION.matcher(message).find()) return null;
        var m = SWITCH.matcher(message.strip());
        if (!m.matches()) return null;
        String target = m.group(3).strip();
        boolean explicit = message.contains("方向") || m.group(1) != null;
        target = target.replaceFirst("(?:这个)?(?:求职|职业)?方向$", "").strip();
        return new ChatDirectionIntent(m.group(1), target, explicit);
    }
    static String normalize(String text) {
        return text.toLowerCase(Locale.ROOT).replaceAll("\\s+","");
    }
}
