package com.fieldward.mentor;

import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

class ChatForgetIntentTest {
    @Test void recognizesRequestsAddressedToMentorAboutTheStudentsOwnData() {
        for (String message : new String[]{"请忘记我的电话号码","忘掉这件事","请帮我忘掉我刚才说的内容","请把我刚才提到的公司忘掉。",
                "我希望你删除我上传的文件","请把我的聊天记录删掉","麻烦你清除我的长期记忆"}) {
            assertThat(ChatForgetIntent.matches(message)).as(message).isTrue();
        }
    }
    @Test void leavesLearningQuestionsNegationsThirdPartiesAndResumeEditingInOrdinaryChat() {
        for (String message : new String[]{"我忘记了密码","请提醒我别忘记面试","不要删除我上传的文件",
                "如何删除文件？","请删除我的简历里的错字","请帮我记住我的电话号码",
                "我同学想让你删除他的简历","他说‘请忘记我的名字’","忘记我的密码怎么办？",
                "请解释 Java 如何忘记历史状态","可以删除我的简历吗","好","确认"}) {
            assertThat(ChatForgetIntent.matches(message)).as(message).isFalse();
        }
    }
}
