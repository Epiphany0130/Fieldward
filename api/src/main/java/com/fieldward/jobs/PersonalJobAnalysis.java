package com.fieldward.jobs;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import tools.jackson.databind.JsonNode;

/** Validates citations; model judgments remain estimates, never verified facts. */
final class PersonalJobAnalysis {
    record Finding(String requirement, String status, List<Long> evidenceIds, String resumeQuote,
            Integer quoteStart, Integer quoteEnd, String quoteDigest) {
        Finding(String requirement,String status,List<Long> evidenceIds,String resumeQuote) {
            this(requirement,status,evidenceIds,resumeQuote,null,null,null);
        }
    }
    record Result(Integer percent, List<Finding> findings) {}
    static Result forStorage(Result result) { return forStorage(result, ""); }
    static Result forStorage(Result result, String resume) {
        return new Result(result.percent(), result.findings().stream().map(f -> {
            int start=f.resumeQuote().isEmpty() ? -1 : resume.indexOf(f.resumeQuote());
            return new Finding(f.requirement(),f.status(),f.evidenceIds(),"",start<0 ? null : start,
                    start<0 ? null : start+f.resumeQuote().length(), start<0 ? null : digest(f.resumeQuote()));
        }).toList());
    }
    static Result hydrate(Result stored, String resume) {
        return new Result(stored.percent(), stored.findings().stream().map(f -> {
            String quote="";
            if (f.quoteStart()!=null && f.quoteEnd()!=null && f.quoteDigest()!=null && f.quoteStart()>=0
                    && f.quoteEnd()>=f.quoteStart() && f.quoteEnd()<=resume.length()) {
                String candidate=resume.substring(f.quoteStart(),f.quoteEnd());
                if (digest(candidate).equals(f.quoteDigest())) quote=candidate;
            }
            return new Finding(f.requirement(),f.status(),f.evidenceIds(),quote);
        }).toList());
    }
    private static String digest(String value) {
        try { return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(value.getBytes(java.nio.charset.StandardCharsets.UTF_8))); }
        catch (java.security.NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }
    static Result validate(JsonNode node, String job, String resume, java.util.Map<Long,String> evidence, java.util.Map<String,String> catalog) {
        return validate(node, job, resume, evidence, catalog, java.util.Map.of());
    }
    static Result validate(JsonNode node, String job, String resume, java.util.Map<Long,String> evidence, java.util.Map<String,String> catalog, java.util.Map<Long,String> needsPractice) {
        var score=node.path("percent"); var findings=node.path("findings");
        if (!score.isIntegralNumber() || score.asInt()<0 || score.asInt()>100 || !findings.isArray() || findings.isEmpty() || findings.size()>100) throw new IllegalArgumentException("invalid analysis");
        var result=new ArrayList<Finding>(); var seen=new HashSet<String>();
        for (var item: findings) {
            String quote=item.path("requirement").asString(""); String status=item.path("status").asString("");
            String resumeQuote=item.path("resumeQuote").asString(""); var idsNode=item.path("evidenceIds");
            if (quote.isBlank() || quote.length()>1000 || !job.contains(quote) || JobRequirementExtractor.excluded(quote) || !seen.add(quote)
                    || !Set.of("SUPPORTED","SELF_REPORTED","PENDING","MISSING").contains(status) || !idsNode.isArray() || idsNode.size()>50
                    || resumeQuote.length()>1000 || (!resumeQuote.isBlank() && !resume.contains(resumeQuote))) throw new IllegalArgumentException("ungrounded analysis");
            var ids=new ArrayList<Long>();
            for (var id: idsNode) { if (!id.isIntegralNumber() || !evidence.containsKey(id.asLong()) || ids.contains(id.asLong())) throw new IllegalArgumentException("invalid evidence"); ids.add(id.asLong()); }
            if (status.equals("SUPPORTED") && ids.isEmpty()) throw new IllegalArgumentException("unsupported evidence");
            if (status.equals("SUPPORTED")) {
                if (unresolvedParallel(quote) || quote.matches(".*(?:并|且|同时)(?:具备|具有|有)(?:项目|实践|实战|实习|工作经验).*")
                        || quote.matches(".*(?:并且|并|且|同时)(?:熟悉|掌握|了解|精通|具备|具有).*")) ids.clear();
                ids.removeIf(id -> !related(quote, evidence.get(id), catalog));
                if (ids.isEmpty()) { status="PENDING"; resumeQuote=""; }
            }
            if (status.equals("SELF_REPORTED") && (resumeQuote.isBlank() || !ids.isEmpty())) throw new IllegalArgumentException("missing resume quote");
            if ((status.equals("PENDING") || status.equals("MISSING")) && (!ids.isEmpty() || !resumeQuote.isBlank())) throw new IllegalArgumentException("contradictory evidence");
            result.add(new Finding(quote,status,List.copyOf(ids),resumeQuote));
        }
        // Surface clauses the model omitted as unknown, rather than silently treating them as covered.
        for (String fragment : job.split("[\\n；;。，,、]+|(?:并且|并|且|同时)(?=熟悉|掌握|了解|精通|(?:具备|具有)(?!项目|实践|实战|实习|工作经验))|并可(?=每周|每星期|到岗|入职|实习|工作地点|毕业)|(?:并|且|同时)(?:具备|具有|有)(?=项目|实践|实战|实习|工作经验)|和(?=项目|实践|实战|工作经验)|(?<=[A-Za-z0-9])\\s*(?:以及|和|与|及)\\s*(?=[A-Za-z0-9])|(?i:\\band\\b)")) {
            String clause = fragment.strip();
            if (clause.isEmpty() || JobRequirementExtractor.excluded(clause)) continue;
            boolean covered = result.stream().anyMatch(f -> f.requirement().equals(clause));
            if (!covered) result.add(new Finding(clause, "PENDING", List.of(), ""));
        }
        // The model's own score is ignored. Only complete clauses count, and self-reports
        // and unknowns are not treated as verified. Semantic links remain AI estimates.
        var clauses = java.util.Arrays.stream(job.split("[\\n；;。，,、]+|(?:并且|并|且|同时)(?=熟悉|掌握|了解|精通|(?:具备|具有)(?!项目|实践|实战|实习|工作经验))|并可(?=每周|每星期|到岗|入职|实习|工作地点|毕业)|(?:并|且|同时)(?:具备|具有|有)(?=项目|实践|实战|实习|工作经验)|和(?=项目|实践|实战|工作经验)|(?<=[A-Za-z0-9])\\s*(?:以及|和|与|及)\\s*(?=[A-Za-z0-9])|(?i:\\band\\b)"))
            .map(String::strip).filter(c -> !c.isEmpty() && !JobRequirementExtractor.excluded(c)).distinct().toList();
        long supported = clauses.stream().filter(c -> result.stream().anyMatch(f -> f.requirement().equals(c) && f.status().equals("SUPPORTED"))).count();
        boolean allAssessed = !clauses.isEmpty() && clauses.stream().allMatch(c -> !unresolvedParallel(c) && needsPractice.values().stream().anyMatch(id -> related(c, id, catalog)));
        if (supported == 0 && allAssessed) {
            for (int i=0; i<result.size(); i++) {
                var finding=result.get(i);
                if (!clauses.contains(finding.requirement()) || finding.status().equals("SUPPORTED")) continue;
                var ids=needsPractice.entrySet().stream().filter(e -> related(finding.requirement(),e.getValue(),catalog))
                    .map(java.util.Map.Entry::getKey).sorted().toList();
                if (!ids.isEmpty()) result.set(i,new Finding(finding.requirement(),finding.status(),ids,finding.resumeQuote()));
            }
        }
        Integer percent = clauses.isEmpty() || (supported == 0 && !allAssessed) ? null : (int)Math.round(100.0 * supported / clauses.size());
        return new Result(percent,List.copyOf(result));
    }
    // Unresolved conjunctions may contain multiple requirements; never infer full coverage from one citation.
    private static boolean unresolvedParallel(String clause) {
        return clause.matches(".*(?:和|与|或|以及).*");
    }
    private static boolean related(String quote, String capability, java.util.Map<String,String> catalog) {
        String title=catalog.get(capability);
        if (title == null) return false;
        String tail=capability.substring(capability.lastIndexOf(':')+1);
        String tokens=title+"、"+tail;
        for (String raw:tokens.split("[、，,\\s]+|与|或")) {
            String token=raw.strip();
            if (token.length()<2) continue;
            String pattern=java.util.regex.Pattern.quote(token);
            if (token.matches("[A-Za-z0-9]+")) pattern="(?<![A-Za-z0-9])"+pattern+"(?![A-Za-z0-9])";
            if (java.util.regex.Pattern.compile(pattern,java.util.regex.Pattern.CASE_INSENSITIVE | java.util.regex.Pattern.UNICODE_CASE).matcher(quote).find()) return true;
        }
        return false;
    }

}
