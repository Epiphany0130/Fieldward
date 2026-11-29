package com.fieldward.mentor;

import java.util.HashSet;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class GuidanceProvenanceTest {
    @Test
    void sessionChangeAfterReadDoesNotReplaceTheRecordedSource() {
        var mapper = mock(SkillSessionMapper.class);
        String first = "{\"phase\":\"LEARNING\",\"topics\":[\"SQL\"],\"selfMarks\":{},\"testTopics\":[],\"grades\":[],\"studyTopics\":[\"SQL\"],\"lessonIndex\":0}";
        String second = first.replace("SQL", "Java");
        when(mapper.bySide(1L, 2L)).thenReturn(new SkillSessionMapper.Stored(10, 1, 2, 1, first), new SkillSessionMapper.Stored(20, 1, 2, 1, second));
        var skills = new SkillSessions(mapper, null, null, null, new JsonMapper(), null, null, null, null);
        var references = new HashSet<MentorProvenance.Reference>();
        assertThat(skills.guidance(1, 2L, references)).contains("SQL");
        assertThat(references).containsExactly(new MentorProvenance.Reference(MentorProvenance.Type.SKILL_SESSION, 10));
        verify(mapper, times(1)).bySide(1L, 2L);
    }
}
