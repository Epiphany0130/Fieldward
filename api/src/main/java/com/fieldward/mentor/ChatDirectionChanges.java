package com.fieldward.mentor;

import java.util.Arrays;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

@Service
class ChatDirectionChanges {
    record Choice(String id, String title, String roles) {
        boolean matches(String name) {
            String key = ChatDirectionIntent.normalize(name);
            if (key.length() < 2) return false;
            return id.equalsIgnoreCase(key) || ChatDirectionIntent.normalize(title).contains(key)
                || Arrays.stream(roles.split("[·、，,]")).anyMatch(role -> ChatDirectionIntent.normalize(role).contains(key));
        }
        boolean exact(String name) {
            String key = ChatDirectionIntent.normalize(name);
            return id.equalsIgnoreCase(key) || ChatDirectionIntent.normalize(title).equals(key);
        }
    }
    record Request(String targetId, String reply) {}
    private final JdbcTemplate db;
    private final DirectionChangeService changes;
    ChatDirectionChanges(JdbcTemplate db, DirectionChangeService changes) { this.db=db; this.changes=changes; }

    Request interpret(long account, String text) {
        var intent = ChatDirectionIntent.parse(text);
        if (intent == null) return null;
        var choices = db.query("""
            SELECT id,title,roles FROM career_directions d
            WHERE EXISTS(SELECT 1 FROM career_route_items i WHERE i.direction_id=d.id AND i.version=
                (SELECT max(version) FROM career_route_versions v WHERE v.direction_id=d.id))
            ORDER BY title
            """, (r,n) -> new Choice(r.getString(1),r.getString(2),r.getString(3)));
        var names = intent.target().split("(?:或者|还是|或|、)");
        var matches = choices.stream().filter(c -> Arrays.stream(names).anyMatch(c::matches)).toList();
        if (names.length == 1) {
            var exact = matches.stream().filter(c -> c.exact(intent.target())).toList();
            if (exact.size() == 1) matches = exact;
        }
        if (matches.isEmpty() && !intent.explicitDirection()) return null;
        // The comparison and the target named in the message must refer to the same active assessment.
        changes.lock(account);
        String current = db.query("""
            SELECT a.direction_id FROM career_targets t JOIN career_assessments a ON a.id=t.assessment_id
            WHERE t.account_id=? AND a.account_id=t.account_id
            """,(r,n) -> r.getString(1),account).stream().findFirst().orElse(null);
        if (current==null) return new Request(null,"你还没有选择求职方向。请先在工作台选择一个方向，也可以继续探索。");
        if (intent.from()!=null && choices.stream().noneMatch(c -> c.id().equals(current) && c.matches(intent.from())))
            return new Request(null,"你提到的原方向和当前目标不同。请在工作台核对当前方向，再告诉我想换到哪个方向。");
        if (names.length != 1 || matches.size() != 1) {
            var options = matches.isEmpty() ? choices : matches;
            var labels = options.stream().map(Choice::title).limit(12).toList();
            return new Request(null,"你想换到哪个职业方向？可选方向包括："+String.join("、",labels)+"。请用“我想换到 + 方向名称”告诉我。");
        }
        var target=matches.getFirst();
        if (target.id().equals(current)) return new Request(null,"你当前的求职方向已经是"+target.title()+"。");
        return new Request(target.id(),null);
    }

    String reply(long account, long turn, Request request) {
        if (request.targetId()==null) return request.reply();
        var proposal = changes.propose(account,request.targetId());
        db.update("UPDATE direction_change_proposals SET cancelled_at=now() WHERE account_id=? AND chat_turn_id IS NOT NULL AND cancelled_at IS NULL AND confirmed_assessment_id IS NULL",account);
        db.update("UPDATE direction_change_proposals SET chat_turn_id=? WHERE account_id=? AND id=?",turn,account,proposal.id());
        return changes.chatText(request.targetId(),proposal);
    }
}
