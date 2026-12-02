package com.fieldward.mentor;

import java.util.Optional;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

@Service
class ChatForgetRequests {
    private static final String CONFIRM = "确认遗忘 ";
    private static final String CANCEL = "取消遗忘 ";
    private final Optional<ChatForgetAccess> access;
    private final ForgetRequestService requests;

    ChatForgetRequests(Optional<ChatForgetAccess> access, ForgetRequestService requests) {
        this.access = access;
        this.requests = requests;
    }

    boolean matches(String message) {
        return ChatForgetIntent.matches(message) || message.startsWith(CONFIRM) || message.startsWith(CANCEL);
    }

    Notice handle(long account, Long side, String message) {
        var grant = access.map(policy -> policy.forAccount(account)).orElse(null);
        if (grant == null || side != null)
            return new Notice("遗忘功能尚未开放，这次请求没有删除任何内容。处理范围需要区分长期记忆、原始对话、上传文件和简历版本，待功能开放后再逐项确认。", null, false);
        if (message.equals(grant.request())) {
            var preview = requests.propose(account, message, grant.scope());
            if (!preview.dependencies().isEmpty() || !preview.references().isEmpty()
                    || !preview.sharedSources().isEmpty() || !preview.sharedDependencies().isEmpty())
                return new Notice("所选资料仍有共享来源或关联记录，请保留原件。此次未清理任何资料。", null, false);
            var text = new StringBuilder("本次只处理下列合成资料：");
            for (var item : preview.objects()) {
                String label = switch (item.type()) {
                    case "note" -> "长期记忆";
                    case "turn" -> "原始对话及其引文";
                    case "file" -> "附件原件及 OCR 识别文本";
                    case "resume" -> "简历版本";
                    default -> throw new IllegalStateException("Unknown preview object");
                };
                text.append("\n").append(label)
                        .append(" #").append(item.id()).append("　").append(item.description());
            }
            text.append("\n确认后将清除以上记录及其检索条目。");
            return new Notice(text.toString(), preview.id(), false);
        }
        if (message.startsWith(CONFIRM) || message.startsWith(CANCEL)) {
            boolean confirm = message.startsWith(CONFIRM);
            String id = message.substring((confirm ? CONFIRM : CANCEL).length());
            UUID proposal;
            try { proposal = UUID.fromString(id); }
            catch (IllegalArgumentException e) { throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "确认编号无效"); }
            if (!confirm) {
                requests.cancel(account, proposal);
                return new Notice("已取消遗忘，资料均已保留。", null, false);
            }
            requests.confirm(account, proposal.toString(), grant.scope(), true);
            return new Notice("已清除预览列出的合成资料及其检索条目。", null, true);
        }
        return new Notice("当前隔离演示仅可处理预设的合成样本。", null, false);
    }

    record Notice(String text, String forgetProposal, boolean historyChanged) {}
}
