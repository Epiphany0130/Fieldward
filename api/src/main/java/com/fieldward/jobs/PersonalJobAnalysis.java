package com.fieldward.jobs;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import tools.jackson.databind.JsonNode;

/** Validates citations; model judgments remain estimates, never verified facts. */
final class PersonalJobAnalysis {
    record Finding(String requirement, String status, List<Long> evidenceIds, String resumeQuote) {}
    record Result(Integer percent, List<Finding> findings) {}
    static Result forStorage(Result result) {
        return new Result(result.percent(), result.findings().stream()
            .map(f -> new Finding(f.requirement(),f.status(),f.evidenceIds(),"")) .toList());
    }
    static Result validate(JsonNode node, String job, String resume, Set<Long> evidence) {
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
            for (var id: idsNode) { if (!id.isIntegralNumber() || !evidence.contains(id.asLong()) || ids.contains(id.asLong())) throw new IllegalArgumentException("invalid evidence"); ids.add(id.asLong()); }
            if (status.equals("SUPPORTED") && ids.isEmpty()) throw new IllegalArgumentException("unsupported evidence");
            if (status.equals("SELF_REPORTED") && (resumeQuote.isBlank() || !ids.isEmpty())) throw new IllegalArgumentException("missing resume quote");
            if ((status.equals("PENDING") || status.equals("MISSING")) && (!ids.isEmpty() || !resumeQuote.isBlank())) throw new IllegalArgumentException("contradictory evidence");
            result.add(new Finding(quote,status,List.copyOf(ids),resumeQuote));
        }
        // A cited evidence ID establishes ownership and outcome, not semantic relevance.
        // Until that mapping is independently verified, a numerical score would be misleading.
        return new Result(null,List.copyOf(result));
    }
}
