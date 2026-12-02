package com.fieldward.mentor;

import com.fieldward.mentor.MentorMemory.Source;
import com.fieldward.mentor.MentorTurnMapper.StoredTurn;
import java.time.OffsetDateTime;
import java.util.*;
import java.util.regex.Pattern;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.json.JsonMapper;

/** Resolve saved citation slots to materials owned by this conversation before sending history or SSE. */
@Service
class MentorPublicSources {
    private static final Pattern SLOT=Pattern.compile("S[1-9][0-9]{0,2}");
    private static final Pattern TARGET=Pattern.compile("(/resume/final\\?version=|/api/mentor/files/|/workspace/messages/)([1-9][0-9]{0,18})");
    private static final Pattern LEGACY=Pattern.compile(" · (记忆|消息) #([1-9][0-9]{0,18})$");
    private final NamedParameterJdbcTemplate db;
    private final JsonMapper json;

    MentorPublicSources(NamedParameterJdbcTemplate db,JsonMapper json) { this.db=db; this.json=json; }

    enum Kind { RESUME, FILE, MESSAGE, NOTE }
    record Key(Kind kind,long id) {}
    record Citation(Source source,Key target) {}
    record Original(String label,String href,String text) {}
    record Message(String accountId,String id,String threadTitle,String studentMessage,OffsetDateTime createdAt) {}

    static String messagePath(long id) { return "/workspace/messages/"+id; }

    Message message(long account,long id) {
        return db.query("""
            SELECT c.account_id,t.id,s.title,t.student_message,t.created_at
            FROM mentor_main_conversations c JOIN mentor_turns t ON t.conversation_id=c.id
            LEFT JOIN mentor_side_chats s ON s.conversation_id=c.id AND s.id=t.side_chat_id
            WHERE c.account_id=:account AND t.id=:id AND t.student_message IS NOT NULL
            """,Map.of("account",account,"id",id),(r,n)->new Message(r.getString(1),r.getString(2),
                r.getString(3),r.getString(4),r.getObject(5,OffsetDateTime.class)))
            .stream().findFirst().orElseThrow(()->new ResponseStatusException(HttpStatus.NOT_FOUND,"找不到这条原始留言"));
    }

    private Key target(Source source) {
        if (source==null || source.id()==null || !SLOT.matcher(source.id()).matches()) return null;
        try {
            if (source.href()!=null) {
                var match=TARGET.matcher(source.href());
                if (!match.matches()) return null;
                Kind kind=switch(match.group(1)) {
                    case "/resume/final?version=" -> Kind.RESUME;
                    case "/api/mentor/files/" -> Kind.FILE;
                    default -> Kind.MESSAGE;
                };
                return new Key(kind,Long.parseLong(match.group(2)));
            }
            var legacy=LEGACY.matcher(Objects.toString(source.label(),""));
            if (legacy.find()) return new Key(legacy.group(1).equals("记忆")?Kind.NOTE:Kind.MESSAGE,Long.parseLong(legacy.group(2)));
        } catch (NumberFormatException ignored) { /* Invalid historic identifiers have no public target. */ }
        return null;
    }

    Map<Long,List<Source>> resolve(long conversation,Collection<StoredTurn> turns) {
        var pending=new LinkedHashMap<Long,List<Citation>>();
        var ids=new EnumMap<Kind,Set<Long>>(Kind.class);
        for (var turn:turns) {
            if (turn==null || pending.containsKey(turn.id())) continue;
            var slots=new ArrayList<Citation>();
            for (var source:json.readValue(turn.sources(),Source[].class)) {
                var key=target(source);
                if (key==null) continue;
                ids.computeIfAbsent(key.kind(),ignored->new HashSet<>()).add(key.id());
                slots.add(new Citation(source,key));
            }
            pending.put(turn.id(),slots);
        }
        var materials=new HashSet<Key>();
        var messages=new HashMap<Key,Original>();
        for (var group:ids.entrySet()) {
            var kind=group.getKey();
            var parameters=Map.of("conversation",conversation,"ids",group.getValue());
            if (kind==Kind.FILE || kind==Kind.RESUME) {
                String sql=kind==Kind.FILE ? "SELECT id FROM mentor_files WHERE conversation_id=:conversation AND id IN (:ids)"
                    : "SELECT r.version FROM resume_versions r JOIN mentor_main_conversations c ON c.account_id=r.account_id WHERE c.id=:conversation AND r.version IN (:ids)";
                for (long id:db.queryForList(sql,parameters,Long.class)) materials.add(new Key(kind,id));
                continue;
            }
            String from=kind==Kind.NOTE ? """
                SELECT n.id,t.id,s.title,t.student_message FROM mentor_memory_notes n
                JOIN mentor_turns t ON t.id=n.source_turn_id AND t.conversation_id=n.conversation_id
                LEFT JOIN mentor_side_chats s ON s.conversation_id=t.conversation_id AND s.id=t.side_chat_id
                WHERE n.conversation_id=:conversation AND n.id IN (:ids) AND t.student_message IS NOT NULL
                """ : """
                SELECT t.id,t.id,s.title,t.student_message FROM mentor_turns t
                LEFT JOIN mentor_side_chats s ON s.conversation_id=t.conversation_id AND s.id=t.side_chat_id
                WHERE t.conversation_id=:conversation AND t.id IN (:ids) AND t.student_message IS NOT NULL
                """;
            db.query(from,parameters,(org.springframework.jdbc.core.RowCallbackHandler)r->{
                long original=r.getLong(2);
                messages.put(new Key(kind,r.getLong(1)),new Original(messageLabel(r.getString(3)),messagePath(original),
                    MentorResumes.redactContacts(r.getString(4))));
            });
        }
        var result=new HashMap<Long,List<Source>>();
        pending.forEach((turn,slots)->{
            var visible=new ArrayList<Source>();
            for (var citation:slots) {
                var source=citation.source();
                if (materials.contains(citation.target())) visible.add(source);
                else {
                    var original=messages.get(citation.target());
                    if (original!=null) visible.add(new Source(source.id(),original.label(),original.href(),
                        MentorSearch.excerpt(original.text(),Objects.toString(source.excerpt(),""),260)));
                }
            }
            result.put(turn,List.copyOf(visible));
        });
        return result;
    }

    static String messageLabel(String sideTitle) {
        return sideTitle==null?"主对话中的原始留言":"旁聊「"+MentorResumes.redactContacts(sideTitle)+"」中的原始留言";
    }
}
