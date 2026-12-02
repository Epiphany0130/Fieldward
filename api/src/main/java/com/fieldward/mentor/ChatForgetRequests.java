package com.fieldward.mentor;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

@Service
class ChatForgetRequests {
    private static final String CONFIRM = "确认遗忘 ";
    private static final String CANCEL = "取消遗忘 ";
    private static final String SELECT = "预览遗忘 ";
    private static final Pattern ITEM = Pattern.compile("(对话|本轮记忆|附件|简历) #([1-9][0-9]{0,18})");
    private final ForgetRequestService requests;

    ChatForgetRequests(ForgetRequestService requests) {
        this.requests = requests;
    }

    boolean matches(String message) {
        return ChatForgetIntent.matches(message) || message.startsWith(SELECT)
                || message.startsWith(CONFIRM) || message.startsWith(CANCEL);
    }

    Notice handle(long account, Long side, String message) {
        if (side != null) return new Notice("请到主对话选择要遗忘的资料。", null, false, false);
        if (message.startsWith(CONFIRM) || message.startsWith(CANCEL)) {
            boolean confirm = message.startsWith(CONFIRM);
            UUID proposal;
            try { proposal = UUID.fromString(message.substring((confirm ? CONFIRM : CANCEL).length())); }
            catch (IllegalArgumentException e) { throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "确认编号无效"); }
            if (!confirm) {
                requests.cancel(account, proposal);
                return new Notice("已取消遗忘，资料均已保留。", null, false, false);
            }
            var scope = requests.scopeForConfirmation(account, proposal);
            requests.confirm(account, proposal.toString(), scope, true);
            return new Notice("已清除预览列出的资料及其检索条目。", null, true, false);
        }

        if (!message.startsWith(SELECT)) return new Notice("请选择具体的原始对话、该轮长期记忆、附件或简历版本，然后查看处理范围。", null, false, true);
        String[] entries = message.substring(SELECT.length()).split("，", -1);
        if (entries.length > 12) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "每次最多选择十二项");
        var notes = new LinkedHashSet<Long>();
        var turns = new LinkedHashSet<Long>();
        var files = new LinkedHashSet<Long>();
        var resumes = new LinkedHashSet<Long>();
        for (String entry : entries) {
            var item = ITEM.matcher(entry);
            if (!item.matches()) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请选择具体资料");
            long id;
            try { id = Long.parseLong(item.group(2)); }
            catch (NumberFormatException e) { throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "资料编号无效"); }
            switch (item.group(1)) {
                case "本轮记忆" -> {
                    var linked = requests.notesFromTurn(account, id);
                    if (linked.isEmpty()) return new Notice("所选轮次缺少可单独遗忘的长期记忆，请调整范围。", null, false, true);
                    notes.addAll(linked);
                }
                case "对话" -> turns.add(id);
                case "附件" -> files.add(id);
                case "简历" -> resumes.add(id);
                default -> throw new IllegalStateException();
            }
        }
        return preview(account, message, new ForgetRequestService.Scope(List.copyOf(notes), List.copyOf(turns),
                List.copyOf(files), List.copyOf(resumes)));
    }

    private Notice preview(long account, String selection, ForgetRequestService.Scope scope) {
        var preview = requests.propose(account, selection, scope);
        if (!preview.dependencies().isEmpty() || !preview.references().isEmpty()
                || !preview.sharedSources().isEmpty() || !preview.sharedDependencies().isEmpty()) {
            requests.cancel(account, UUID.fromString(preview.id()));
            var reasons = new LinkedHashSet<String>();
            if (!preview.sharedSources().isEmpty() || !preview.sharedDependencies().isEmpty())
                reasons.add("有其他文件、简历或独立上传原件使用相同来源");
            for (var ref : preview.references()) {
                reasons.add(switch (ref.type()) {
                    case "current_resume" -> "该版本是当前正式简历";
                    case "resume_copy" -> "其他版本或草稿可能含有所选简历的副本";
                    case "diagnosis_snapshot" -> "诊断记录依赖该简历，或历史快照无法确定来源版本";
                    default -> "有关联业务记录需要保留";
                });
            }
            for (var dependent : preview.dependencies()) {
                if (dependent.type().equals("turn")) reasons.add("对话 #" + dependent.id() + " 引用所选资料");
                else if (dependent.type().equals("note")) reasons.add("有所选留言产生的长期记忆仍未勾选");
                else reasons.add("有关联业务记录需要保留");
                if (reasons.size() >= 6) break;
            }
            return new Notice(String.join("；", reasons) + "。本次保留全部资料。", null, false, true);
        }
        var text = new StringBuilder("请核对本次遗忘范围：");
        text.append("\n").append(selection.substring(SELECT.length()));
        for (var item : preview.objects()) {
            String label = switch (item.type()) {
                case "note" -> "长期记忆";
                case "turn" -> "原始对话及其引文";
                case "file" -> "附件原件、提取正文及 OCR 识别文本";
                case "resume" -> "简历版本";
                case "resume_upload" -> "上传原件及提取正文";
                case "resume_ocr" -> "该版本的 OCR 识别文本";
                default -> throw new IllegalStateException("Unknown preview object");
            };
            text.append("\n").append(label).append(" #").append(item.id());
            if (item.type().equals("resume_upload")) text.append("　").append(item.description());
            if (item.type().equals("file") || item.type().equals("turn"))
                text.append("　").append(MentorResumes.clip(item.description(), 160));
        }
        if (!scope.notes().isEmpty() && scope.turns().isEmpty()) text.append("\n保留的原始留言仍可被引用。");
        text.append("\n确认后将清除所列记录及其检索条目。独立输入的相似文字及无法追溯来源的历史内容可能仍然存在。预览在十分钟后失效。");
        return new Notice(text.toString(), preview.id(), false, false);
    }

    record Notice(String text, String forgetProposal, boolean historyChanged, boolean chooseScope) {}
}
