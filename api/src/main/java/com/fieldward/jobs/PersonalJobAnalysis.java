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
    record Result(Integer percent, List<Finding> findings, String scoringText, String reason) {
        Result(Integer percent, List<Finding> findings) { this(percent,findings,null,null); }
    }
    static Result forStorage(Result result) { return forStorage(result, ""); }
    static Result forStorage(Result result, String resume) {
        return new Result(result.percent(), result.findings().stream().map(f -> {
            int start=f.resumeQuote().isEmpty() ? -1 : resume.indexOf(f.resumeQuote());
            return new Finding(f.requirement(),f.status(),f.evidenceIds(),"",start<0 ? null : start,
                    start<0 ? null : start+f.resumeQuote().length(), start<0 ? null : digest(f.resumeQuote()));
        }).toList(),result.scoringText(),result.reason());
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
        }).toList(),stored.scoringText(),stored.reason());
    }
    private static String digest(String value) {
        try { return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(value.getBytes(java.nio.charset.StandardCharsets.UTF_8))); }
        catch (java.security.NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }
    static String scoringText(JsonNode node, String job) { return scoringText(node,job,java.util.Map.of()); }
    static String scoringText(JsonNode node, String job, java.util.Map<String,String> catalog) {
        var clauses=node.path("clauses");
        if (!clauses.isArray() || clauses.isEmpty() || clauses.size()>100) return null;
        var originals=java.util.Arrays.stream(job.split("[\\n；;。，,、]+"))
                .map(String::strip).filter(c -> !c.isEmpty()).toList();
        if (originals.size()!=clauses.size()) return null;
        var selected=new ArrayList<String>();
        for (int i=0;i<originals.size();i++) {
            var item=clauses.get(i); String text=item.path("text").asString(""); String kind=item.path("kind").asString("");
            if (!text.equals(originals.get(i))) return null;
            boolean selectedKind=Set.of("TECHNICAL","PROJECT").contains(kind);
            if (!selectedKind && !Set.of("CONDITION","OTHER").contains(kind)) return null;
            boolean excluded=JobRequirementExtractor.excluded(text);
            if (selectedKind && excluded) return null;
            if (kind.equals("CONDITION") && !excluded) return null;
            if (!selectedKind && text.matches("(?i).*(?:且|并|同时|以及|但|不过|and|but)\\s*(?:熟悉|掌握|精通|了解|具备|具有|要求|需要|有|使用|开发|know|experience|skills?).*")) return null;
            if (kind.equals("OTHER") && text.matches("(?i).*(?:熟悉|掌握|精通|具备|具有|技能|能力要求|项目经验|experience with|proficien|skills required).*")) return null;
            if (kind.equals("OTHER") && catalog.keySet().stream().anyMatch(id -> related(text,id,catalog))) return null;
            if (kind.equals("CONDITION") && catalog.keySet().stream().anyMatch(id -> related(text,id,catalog))) return null;
            if (selectedKind) selected.add(text);
        }
        return String.join("；",selected);
    }
    static Result revalidate(Result stored, String job, String resume, java.util.Map<Long,String> evidence,
            java.util.Map<String,String> catalog, java.util.Map<Long,String> needsPractice, tools.jackson.databind.json.JsonMapper json) {
        try {
            var findings=stored.findings().stream().map(f -> new Finding(f.requirement(),f.status(),
                    f.status().equals("SUPPORTED") ? f.evidenceIds() : List.of(),f.resumeQuote())).toList();
            var input=json.readTree(json.writeValueAsString(new Result(stored.percent() == null ? 0 : stored.percent(),findings)));
            String scoring=stored.scoringText()==null ? job : stored.scoringText();
            if (stored.percent()==null && stored.findings().isEmpty()) return stored;
            var result=validate(input,scoring,resume,evidence,catalog,needsPractice);
            return new Result(stored.percent()==null ? null : result.percent(),result.findings(),stored.scoringText(),stored.reason());
        } catch (RuntimeException invalid) { return new Result(null,List.of()); }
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
                    || negatedContext(job, quote)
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
    private static boolean negatedContext(String job, String quote) {
        return java.util.Arrays.stream(job.split("[\\n；;。，,、]+"))
                .anyMatch(clause -> clause.contains(quote) && clause.matches("(?i).*(?:无需|不需要|不要求|不必|非必需|非必须|可选|optional|not required|no need).*"));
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
        boolean compound = title.matches(".*[、，,\\s].*|.*(?:与|或).*");
        for (String raw:tokens.split("[、，,\\s]+|与|或")) {
            String token=raw.strip();
            if (token.length()<2 || (compound && !token.matches("[A-Za-z0-9]+"))) continue;
            String pattern=java.util.regex.Pattern.quote(token);
            if (token.matches("[A-Za-z0-9]+")) pattern="(?<![A-Za-z0-9])"+pattern+"(?![A-Za-z0-9])";
            if (java.util.regex.Pattern.compile(pattern,java.util.regex.Pattern.CASE_INSENSITIVE | java.util.regex.Pattern.UNICODE_CASE).matcher(quote).find()) return true;
        }
        return false;
    }

}
