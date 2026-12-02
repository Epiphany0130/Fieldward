package com.fieldward.mentor;

import java.util.regex.Pattern;

/** Recognize direct requests about the student's own information, including a demonstrative reference. */
final class ChatForgetIntent {
    private static final String ADDRESS = "(?:(?:请|麻烦)(?:你)?(?:帮我)?|我(?:希望|想让)你|帮我)?";
    private static final String REFERENCE = "(?:我(?:的|刚才|之前|刚刚|曾经|说过|提到|告诉你|上传|发给)|刚才我|这(?:件事|段|条|份|些|个信息))";
    private static final String SOURCE = "(?:我的|我(?:刚才|之前)?(?:上传|发给你|提交)的|这(?:份|段|条))"
            + "(?:第[一二三四五六七八九十0-9]+版)?(?:原始)?(?:聊天记录|对话|长期记忆|记忆|信息|资料|文件|简历(?:版本)?)";
    private static final Pattern FORGET = Pattern.compile(ADDRESS
            + "(?:忘(?:掉|记)" + REFERENCE + ".*?|把" + REFERENCE + ".*?忘(?:掉|记|了)"
            + "|(?:删除|删掉|清除)" + SOURCE + "|把" + SOURCE + "(?:删除|删掉|清除))[吧。！!]*");
    private ChatForgetIntent() {}
    static boolean matches(String message) {
        String text = message.strip();
        return !text.contains("？") && !text.contains("?") && !text.matches(".*(?:吗|怎么办|怎么找回)[。！!]*")
                && FORGET.matcher(text).matches();
    }
}
