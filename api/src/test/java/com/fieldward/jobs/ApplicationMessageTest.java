package com.fieldward.jobs;

import java.util.List;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class ApplicationMessageTest {
    @Test void acceptsOnlyExplicitSingleJobStatements() {
        var jobs = List.of(new JobMapper.JobView(1,"s","a","ACTIVE","Java 实习生","","https://example.com",null));
        assertThat(ApplicationMessage.parse("我已投递Java 实习生", jobs)).isEqualTo(new ApplicationMessage.Intent(1,"APPLIED"));
        assertThat(ApplicationMessage.parse("Java 实习生已经进入面试", jobs)).isEqualTo(new ApplicationMessage.Intent(1,"INTERVIEW"));
        assertThat(ApplicationMessage.parse("Java 实习生还没有进入面试", jobs)).isNull();
        assertThat(ApplicationMessage.parse("我可能会投递Java 实习生", jobs)).isNull();
        assertThat(ApplicationMessage.parse("我已投递", jobs)).isNull();
        assertThat(ApplicationMessage.parse("我已投递Java 实习生吗？", jobs)).isNull();
        assertThat(ApplicationMessage.parse("我已投递Java 实习生", List.of(jobs.getFirst(),jobs.getFirst()))).isNull();
    }
    @Test void understandsNaturalExplicitReportsButRejectsUncertainty() {
        var jobs = List.of(new JobMapper.JobView(1,"s","a","ACTIVE","Java 实习生","","https://example.com",null));
        assertThat(ApplicationMessage.grounded("我昨天投了Java 实习生。", jobs, "Java 实习生", "APPLIED")).isEqualTo(new ApplicationMessage.Intent(1,"APPLIED"));
        assertThat(ApplicationMessage.grounded("Java 实习生收到面试邀请了", jobs, "Java 实习生", "INTERVIEW")).isEqualTo(new ApplicationMessage.Intent(1,"INTERVIEW"));
        assertThat(ApplicationMessage.grounded("我拿到了Java 实习生的 offer！", jobs, "Java 实习生", "OFFER")).isEqualTo(new ApplicationMessage.Intent(1,"OFFER"));
        assertThat(ApplicationMessage.grounded("我没有投Java 实习生", jobs, "Java 实习生", "APPLIED")).isNull();
        assertThat(ApplicationMessage.grounded("我想投Java 实习生", jobs, "Java 实习生", "APPLIED")).isNull();
        assertThat(ApplicationMessage.grounded("如果我投了Java 实习生", jobs, "Java 实习生", "APPLIED")).isNull();
        assertThat(ApplicationMessage.grounded("Java 实习生收到面试邀请了吗？", jobs, "Java 实习生", "INTERVIEW")).isNull();
        assertThat(ApplicationMessage.grounded("朋友投了Java 实习生", jobs, "Java 实习生", "APPLIED")).isNull();
        assertThat(ApplicationMessage.mayDescribeProgress("我昨天投了Java 实习生。" )).isTrue();
    }
    @Test void avoidsMisattributionAndOrdinaryInterviewAdvice() {
        var jobs = List.of(new JobMapper.JobView(1,"s","a","ACTIVE","岗位","","https://example.com",null));
        assertThat(ApplicationMessage.mayDescribeProgress("帮我准备面试")).isFalse();
        assertThat(ApplicationMessage.mayDescribeProgress("我投了岗位，该如何准备面试？")).isFalse();
        assertThat(ApplicationMessage.isProgressStatement("我已投递岗位，该如何准备面试？")).isFalse();
        assertThat(ApplicationMessage.grounded("我拒绝了岗位的 offer", jobs, "岗位", "REJECTED")).isNull();
        assertThat(ApplicationMessage.grounded("我撤回了岗位的简历建议", jobs, "岗位", "WITHDRAWN")).isNull();
        assertThat(ApplicationMessage.grounded("我开玩笑说我投了岗位", jobs, "岗位", "APPLIED")).isNull();
        assertThat(ApplicationMessage.grounded("我投了岗位的竞争对手", jobs, "岗位", "APPLIED")).isNull();
        var negativeTitle = List.of(new JobMapper.JobView(2,"s","b","ACTIVE","不凡工程师","","https://example.com",null));
        assertThat(ApplicationMessage.grounded("我投了不凡工程师", negativeTitle, "不凡工程师", "APPLIED")).isEqualTo(new ApplicationMessage.Intent(2,"APPLIED"));
    }
}
