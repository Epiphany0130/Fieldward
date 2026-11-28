package com.fieldward.jobs;

import java.util.List;
import java.util.Map;

final class ApplicationMessage {
    private static final Map<String,String> PREFIXES = Map.of("我已投递", "APPLIED", "我已经投递", "APPLIED", "我进入面试", "INTERVIEW", "我拿到录用", "OFFER", "我被拒绝", "REJECTED", "我已撤回", "WITHDRAWN");
    private static final Map<String,String> SUFFIXES = Map.of("已经进入面试", "INTERVIEW", "已进入面试", "INTERVIEW", "已经投递", "APPLIED", "已投递", "APPLIED");
    static Intent parse(String message, List<JobMapper.JobView> jobs) {
        String clean = message.strip();
        for (var prefix : PREFIXES.entrySet()) {
            if (!clean.startsWith(prefix.getKey())) continue;
            String title = clean.substring(prefix.getKey().length()).strip();
            var matches = jobs.stream().filter(job -> job.title().equals(title)).toList();
            if (matches.size() == 1) return new Intent(matches.getFirst().id(),prefix.getValue());
        }
        for (var suffix : SUFFIXES.entrySet()) {
            if (!clean.endsWith(suffix.getKey())) continue;
            String title = clean.substring(0, clean.length() - suffix.getKey().length()).strip();
            var matches = jobs.stream().filter(job -> job.title().equals(title)).toList();
            if (matches.size() == 1) return new Intent(matches.getFirst().id(),suffix.getValue());
        }
        return null;
    }
    static boolean isProgressStatement(String message) { return !asksForAdvice(message) && (PREFIXES.keySet().stream().anyMatch(message.strip()::startsWith) || SUFFIXES.keySet().stream().anyMatch(message.strip()::endsWith)); }
    // The model may propose an interpretation, but never supplies authority to write.
    private static boolean asksForAdvice(String message) {
        return message.matches("(?s).*(？|\\?|如何|怎么|怎么办|请问|帮我|建议|能否|是否|吗|么).*" );
    }
    static boolean mayDescribeProgress(String message) {
        return !asksForAdvice(message) && message.toLowerCase(java.util.Locale.ROOT).matches("(?s).*(投了|投递了|已投递|已经投递|收到面试邀请|收到面试通知|进入面试|拿到.{0,40}offer|获得.{0,40}offer|被拒绝|被淘汰|撤回了).* ".strip());
    }
    static Intent grounded(String message, List<JobMapper.JobView> jobs, String title, String status) {
        if (title == null || title.isBlank() || status == null || !message.contains(title)) return null;
        var matches = jobs.stream().filter(job -> job.title().equals(title)).toList();
        if (matches.size() != 1 || jobs.stream().filter(job -> message.contains(job.title())).count() != 1) return null;
        // Match the complete assertion, so evidence for another object or a quoted scenario cannot authorize a write.
        String text = message.toLowerCase(java.util.Locale.ROOT).strip();
        String job = java.util.regex.Pattern.quote(title.toLowerCase(java.util.Locale.ROOT));
        String time = "(?:昨天|今天|前天|刚刚|刚才|已经|已|最近)?";
        String ending = "[。！!\\s]*";
        String assertion = switch (status) {
            case "APPLIED" -> "我" + time + "(?:投了|投递了|已投递|已经投递)\\s*" + job;
            case "INTERVIEW" -> "(?:我(?:的)?|)" + job + "(?:的)?(?:已经|已)?(?:收到面试邀请|收到面试通知|进入面试)(?:了)?";
            case "OFFER" -> "我" + time + "(?:拿到|拿到了|获得|获得了|收到|收到了)\\s*" + job + "的\\s*(?:offer|录用通知)";
            case "REJECTED" -> "(?:我(?:的)?|)" + job + "(?:已经|已)?(?:被拒绝|被淘汰)(?:了)?";
            case "WITHDRAWN" -> "我" + time + "(?:撤回了|撤销了)\\s*" + job + "(?:的投递|的申请)";
            default -> "(?!)";
        };
        if (!text.matches(assertion + ending)) return null;
        return new Intent(matches.getFirst().id(), status);
    }
    record Intent(long jobId, String status) {}
}
