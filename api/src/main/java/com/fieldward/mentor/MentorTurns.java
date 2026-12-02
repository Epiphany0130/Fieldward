package com.fieldward.mentor;

import com.fieldward.credits.CreditService;
import com.fieldward.credits.ExpiredCreditCleanup;
import com.fieldward.mentor.MentorTurnMapper.StoredTurn;
import com.fieldward.mentor.MentorTurnMapper.TurnView;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
class MentorTurns {
    static final long STREAM_TIMEOUT_MS = 60_000L;
    private static final int LEASE_SECONDS = 75;
    private static final int PAGE_SIZE = 30;
    private static final int CONTEXT_BUDGET = 56_000;
    private final MentorTurnMapper mapper;
    private final ChatDirectionChanges directionChat;
    private final DirectionChangeService directionChanges;
    private final CapabilityChallenges challenges;
    private static final java.util.regex.Pattern CHALLENGE = java.util.regex.Pattern.compile("^质疑记录\\s+(\\d{1,19})[：:]\\s*(.+)$", java.util.regex.Pattern.DOTALL);
    private final CreditService credits;
    private final ExpiredCreditCleanup expiredCredits;
    private final MentorMemory memory;
    private final MentorProvenance provenance;
    private final MentorGenerationBarrier barrier;
    private final CareerPlans careers;
    private final SkillSessions skills;
    private final LearningMapper learning;
    private final InterviewReports interviews;
    private final com.fieldward.jobs.ApplicationService applications;

    MentorTurns(MentorTurnMapper mapper, MentorMemory memory, MentorProvenance provenance, CareerPlans careers, SkillSessions skills, CreditService credits, ExpiredCreditCleanup expiredCredits, LearningMapper learning, InterviewReports interviews, com.fieldward.jobs.ApplicationService applications, MentorGenerationBarrier barrier, CapabilityChallenges challenges, ChatDirectionChanges directionChat, DirectionChangeService directionChanges) {
        this.directionChat = directionChat;
        this.directionChanges = directionChanges;
        this.challenges = challenges;
        this.barrier = barrier;
        this.applications = applications;
        this.learning = learning;
        this.interviews = interviews;
        this.expiredCredits = expiredCredits;
        this.credits = credits;
        this.mapper = mapper;
        this.memory = memory;
        this.provenance = provenance;
        this.careers = careers;
        this.skills = skills;
    }

    History history(long accountId, Long side, Long before, String watch, boolean available) {
        long conversation = requireConversation(mapper.findConversation(accountId));
        requireSide(conversation, side);
        var stored = mapper.history(conversation, side, before, PAGE_SIZE + 1);
        var page = stored.subList(0, Math.min(PAGE_SIZE, stored.size()));
        var active = mapper.active(conversation, side);
        var watched = watch == null ? null : mapper.observe(conversation, side, watch);
        String nextBefore = stored.size() > PAGE_SIZE ? Long.toString(page.getLast().id()) : null;
        var visible = new java.util.ArrayList<>(page);
        if (active!=null) visible.add(active);
        if (watched!=null) visible.add(watched);
        var sources = memory.publicSources(conversation,visible);
        return new History(Long.toString(accountId), available, page.reversed().stream().map(turn -> view(turn,sources)).toList(),
                nextBefore,view(active,sources),view(watched,sources));
    }

    @Transactional
    public StoredTurn claim(long accountId, Long side, String requestId, String rawMessage, boolean available) {
        expiredCredits.recover(accountId);
        String message = rawMessage.strip();
        if (message.indexOf(0) >= 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "消息包含不支持的字符");
        }
        var directionRequest = side == null ? directionChat.interpret(accountId,message) : null;
        long conversation = requireConversation(mapper.lockConversation(accountId));
        requireSide(conversation, side);
        if (careers.needsOnboarding(conversation)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "请先选择职业方向并完成简历匹配分析");
        }
        if (skills.testing(conversation, side)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "请在技能核验旁聊提交作答或开始带学");
        }
        for (var expired : mapper.expire(conversation, side)) credits.releaseIfPresent(creditRequest(expired));
        var previous = mapper.find(conversation, side, requestId);
        if (previous != null) {
            if (!message.equals(previous.studentMessage())) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "该消息编号已用于其他内容");
            }
            if (previous.status() == MentorTurnMapper.Status.COMPLETED) return previous;
        }
        boolean applicationMessage = freeApplicationMessage(message);
        if (!available && !applicationMessage && directionRequest == null) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "当前环境尚未配置 Mentor 模型");
        if (mapper.active(conversation, side) != null) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Mentor 正在回复，请稍后再试");
        }
        StoredTurn turn;
        if (previous != null) {
            credits.releaseIfPresent(creditRequest(previous));
            turn = mapper.retry(previous.id(), LEASE_SECONDS);
        } else {
            turn = mapper.start(conversation, side, requestId, message, LEASE_SECONDS);
        }
        provenance.bindClaim(turn);
        if (directionRequest != null) {
            String reply = directionChat.reply(accountId,turn.id(),directionRequest);
            var completed = mapper.complete(turn.id(), turn.attempt(), reply, memory.writeSources(List.of()));
            if (completed == null) throw new ResponseStatusException(HttpStatus.CONFLICT, "对话已过期");
            return completed;
        }
        if (!applicationMessage) {
            String stage = side != null && learning.context(conversation,side) != null ? "LEARNING" : "FREE";
            credits.reserveAi(accountId,creditRequest(turn),stage);
        }
        if (previous==null) memory.capture(turn);
        return turn;
    }

    @Transactional
    public StreamClaim claimStream(long accountId, Long side, String requestId, String rawMessage, boolean available) {
        var turn = claim(accountId, side, requestId, rawMessage, available);
        return new StreamClaim(turn, provenance.currentEpoch(turn.conversationId()), accountId);
    }

    record StreamClaim(StoredTurn turn, long epoch, long accountId) { }

    MentorModel.UsageContext usageContext(StoredTurn turn, String operation) {
        Long account = mapper.accountForConversation(turn.conversationId());
        return usageContext(turn, operation, account);
    }

    MentorModel.UsageContext usageContext(StoredTurn turn, String operation, Long account) {
        return new MentorModel.UsageContext(account, operation, turn.requestId(),
                account == null || freeApplicationMessage(turn.studentMessage()) ? null : creditRequest(turn));
    }

    private boolean freeApplicationMessage(String message) {
        return applications.isApplicationMessage(message) || CHALLENGE.matcher(message).matches();
    }

    private String creditRequest(StoredTurn turn) { return "mentor:" + turn.id() + ":" + turn.attempt(); }

    @Transactional
    public StoredTurn completeApplicationMessage(StoredTurn turn) {
        barrier.lockWriter(turn.conversationId());
        Long account = mapper.accountForConversation(turn.conversationId());
        if (account == null) return null;
        var challenge = CHALLENGE.matcher(turn.studentMessage());
        String reply;
        if (challenge.matches()) {
            try {
                long evidence=Long.parseLong(challenge.group(1));
                challenges.create(account,"mentor-turn:" + turn.id(),evidence,challenge.group(2).strip());
                reply="已记录你的质疑。请前往学习路线，在对应记录下选择核实；核验前原判断保持不变。";
            } catch (NumberFormatException | ResponseStatusException invalid) {
                reply="找不到可质疑的记录，请在学习路线查看记录编号后，以“质疑记录 编号：原因”重新发送。";
            }
        } else reply = applications.updateFromMessage(account, turn.studentMessage(), "mentor-turn:" + turn.id());
        if (reply == null) return null;
        var completed = mapper.complete(turn.id(), turn.attempt(), reply, memory.writeSources(List.of()));
        if (completed == null) throw new ResponseStatusException(HttpStatus.CONFLICT, "对话已过期");
        if (turn.sideChatId() != null && reply.startsWith("已更新")) mapper.openLearning(turn.conversationId(), reply, memory.writeSources(List.of()));
        return completed;
    }

    boolean mayDescribeApplication(StoredTurn turn) { return applications.mayDescribeProgress(turn.studentMessage()); }

    @Transactional
    public StoredTurn completeApplicationInterpretation(StoredTurn turn, String title, String status) {
        barrier.lockWriter(turn.conversationId());
        Long account = mapper.accountForConversation(turn.conversationId());
        if (account == null) throw new ResponseStatusException(HttpStatus.CONFLICT, "对话已过期");
        String reply = applications.updateFromInterpretation(account, turn.studentMessage(), "mentor-turn:" + turn.id(), title, status);
        var completed = mapper.complete(turn.id(), turn.attempt(), reply, memory.writeSources(List.of()));
        if (completed == null) throw new ResponseStatusException(HttpStatus.CONFLICT, "对话已过期");
        credits.settleAi(creditRequest(turn));
        if (turn.sideChatId() != null && reply.startsWith("已更新")) mapper.openLearning(turn.conversationId(), reply, memory.writeSources(List.of()));
        return completed;
    }

    @Transactional
    public StoredTurn complete(StoredTurn turn, String reply, List<MentorMemory.Source> sources) {
        barrier.lockWriter(turn.conversationId());
        var completed = mapper.complete(turn.id(), turn.attempt(), reply, memory.writeSources(sources));
        if (completed != null) credits.settleAi(creditRequest(turn));
        return completed;
    }

    @Transactional
    public void interrupt(StoredTurn turn) {
        barrier.lockWriter(turn.conversationId());
        if (mapper.interrupt(turn.id(), turn.attempt()) == 1) credits.releaseIfPresent(creditRequest(turn));
    }

    @Transactional
    public Generation context(StoredTurn turn) {
        long generationEpoch = provenance.begin(turn);
        if (generationEpoch != provenance.claimedEpoch(turn))
            throw new ResponseStatusException(HttpStatus.CONFLICT, "对话已过期");
        var prior = new ArrayList<MentorModel.Message>();
        var recent = new HashSet<Long>();
        int remaining = CONTEXT_BUDGET - turn.studentMessage().length();
        for (var completed : mapper.context(turn.conversationId(), turn.sideChatId(), turn.id())) {
            String student = completed.studentMessage();
            int length = completed.mentorReply().length() + (student == null ? 0 : student.length());
            if (length > remaining) break;
            prior.add(new MentorModel.Message("assistant", completed.mentorReply()));
            if (student != null) prior.add(new MentorModel.Message("user", student));
            recent.add(completed.id());
            remaining -= length;
        }
        var messages = new ArrayList<>(prior.reversed());
        var references = new HashSet<MentorProvenance.Reference>();
        var guidance = skills.guidance(turn.conversationId(), turn.sideChatId(), references);
        if (guidance.isBlank()) {
            guidance = careers.guidance(turn.conversationId(), references) + "\n" + skills.overview(turn.conversationId(), references);
        }
        guidance += "\n如果学生质疑诊断或技能判断，认真询问具体是哪一项和原因，告知可在学习路线对应能力的「质疑已有判断」提交，也可在聊天中明确输入“质疑记录 编号：原因”；通过独立核验更新证据。不要声称你已修改状态或确认结果。";
        var topic = learning.context(turn.conversationId(), turn.sideChatId());
        if (topic != null) {
            guidance += "\n当前旁聊是学生主动选择的学习主题：" + topic.title()
                    + "。相关学习目标：" + (topic.objectives() == null ? "按学生需要确定" : topic.objectives())
                    + "。结合学生回答解释概念并给出小练习，一次只问一个问题；不要把学习或自述当作验证通过。";
        }
        var interviewContext = interviews.context(turn.conversationId(), turn.sideChatId());
        if (interviewContext != null) guidance += "\n当前旁聊用于面经复习，请结合以下回答要点和反馈引导学生：" + interviewContext.text();
        if (!guidance.isBlank()) messages.add(new MentorModel.Message("user", guidance));
        var context = memory.retrieve(turn, recent);
        references.addAll(context.references());
        if (topic != null) references.add(new MentorProvenance.Reference(MentorProvenance.Type.LEARNING, topic.capabilityId()));
        if (interviewContext != null) references.add(new MentorProvenance.Reference(MentorProvenance.Type.INTERVIEW, interviewContext.sessionId()));
        for (long id : recent) references.add(new MentorProvenance.Reference(MentorProvenance.Type.TURN, id));
        provenance.record(turn, generationEpoch, references);
        messages.add(new MentorModel.Message("user", context.prompt()));
        messages.add(new MentorModel.Message("user", turn.studentMessage()));
        return new Generation(messages, context.sources());
    }

    String verifyCitations(String reply, List<MentorMemory.Source> sources) {
        return memory.validateReferences(reply, sources);
    }

    TurnView view(StoredTurn turn) {
        if (turn == null) return null;
        return view(turn,memory.publicSources(turn.conversationId(),List.of(turn)));
    }
    private TurnView view(StoredTurn turn,java.util.Map<Long,List<MentorMemory.Source>> byTurn) {
        if (turn==null) return null;
        var sources=byTurn.get(turn.id());
        return new TurnView(Long.toString(turn.id()), turn.requestId(), turn.studentMessage(), memory.validateReferences(turn.mentorReply(),sources),
                turn.status(), turn.createdAt(), sources,
                turn.sideChatId()==null && turn.status()==MentorTurnMapper.Status.COMPLETED && ChatDirectionIntent.parse(turn.studentMessage())!=null
                    ? directionChanges.action(turn.id()) : null);
    }

    TurnView interruptedView(StoredTurn turn) {
        return new TurnView(Long.toString(turn.id()), turn.requestId(), turn.studentMessage(), null,
                MentorTurnMapper.Status.INTERRUPTED, turn.createdAt(), List.of(), null);
    }

    List<MentorTurnMapper.ListedSide> sides(long accountId) {
        return mapper.sides(requireConversation(mapper.findConversation(accountId)));
    }

    @Transactional
    public MentorTurnMapper.Side createSide(long accountId, String title) {
        String cleaned = title.strip();
        if (cleaned.isBlank() || cleaned.indexOf(0) >= 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请输入旁聊名称");
        }
        long conversation = requireConversation(mapper.findConversation(accountId));
        mapper.createSide(conversation, cleaned);
        return mapper.sideByTitle(conversation, cleaned);
    }

    void requireThread(long accountId, Long side) {
        requireSide(requireConversation(mapper.findConversation(accountId)),side);
    }

    private void requireSide(long conversation, Long side) {
        if (side != null && mapper.findSide(conversation, side) == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "找不到该旁聊");
        }
    }

    private long requireConversation(Long conversation) {
        if (conversation == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "创建第一份简历后即可开启主对话");
        }
        return conversation;
    }

    record History(String accountId, boolean available, List<TurnView> turns, String nextBefore,
                   TurnView active, TurnView watched) {}

    record Generation(List<MentorModel.Message> messages, List<MentorMemory.Source> sources) {}
}
