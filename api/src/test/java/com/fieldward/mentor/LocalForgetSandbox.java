package com.fieldward.mentor;

import com.fieldward.FieldwardApplication;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import java.util.List;
import java.util.UUID;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.web.server.servlet.context.ServletWebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.factory.PasswordEncoderFactories;

/** Manual localhost entry point. Every launch seeds its own new PostgreSQL instance. */
public final class LocalForgetSandbox {
    static final String EMAIL = "forget-student@test.invalid";
    static final String REQUEST = "请忘记我的紫藤样本记忆、对话、附件和第2版简历";
    static final String FACT = "紫藤样本 VioletFixture";

    record Fixture(long owner, long conversation, long otherConversation, long origin, long cached, long note,
                   long selectedFile, long otherFile, String fileHash, String password, ChatForgetAccess.Grant grant) {}

    static ConfigurableApplicationContext start(EmbeddedPostgres postgres) {
        DataSource dataSource = postgres.getPostgresDatabase();
        Flyway.configure().dataSource(dataSource).baselineVersion("1").load().baseline();
        Flyway.configure().dataSource(dataSource).load().migrate();
        Fixture fixture = seed(new JdbcTemplate(dataSource));
        var app = new SpringApplication(FieldwardApplication.class);
        app.addInitializers(context -> {
            var sandbox = (org.springframework.context.support.GenericApplicationContext) context;
            sandbox.registerBean("sandboxForgetRequests", SandboxForgetRequestService.class,
                    () -> new SandboxForgetRequestService(context.getBean(JdbcTemplate.class),
                            context.getBean(tools.jackson.databind.json.JsonMapper.class),
                            context.getBean(com.fieldward.credits.CreditService.class), fixture),
                    definition -> definition.setPrimary(true));
            var beans = context.getBeanFactory();
            beans.registerSingleton("dataSource", dataSource);
            beans.registerSingleton("forgetFixture", fixture);
            beans.registerSingleton("forgetAccess", (ChatForgetAccess) owner -> owner == fixture.owner() ? fixture.grant() : null);
        });
        return app.run("--server.address=127.0.0.1", "--server.port=0", "--spring.flyway.enabled=false",
                "--server.servlet.session.cookie.secure=false", "--fieldward.mentor.api-key=", "--fieldward.admin.email=",
                "--fieldward.admin.password=", "--fieldward.jobs.lever-china-enabled=false",
                "--fieldward.jobs.lever-wing-enabled=false", "--fieldward.mentor.ocr.enabled=false");
    }

    private static Fixture seed(JdbcTemplate db) {
        String password = UUID.randomUUID().toString();
        String hashed = PasswordEncoderFactories.createDelegatingPasswordEncoder().encode(password);
        long owner = account(db, EMAIL, hashed);
        long other = account(db, "forget-control@test.invalid", PasswordEncoderFactories.createDelegatingPasswordEncoder().encode(UUID.randomUUID().toString()));
        long conversation = conversation(db, owner);
        long otherConversation = conversation(db, other);
        long origin = turn(db, conversation, FACT, "已记录", "[]");
        long note = db.queryForObject("""
                INSERT INTO mentor_memory_notes(conversation_id,source_turn_id,category,body)
                VALUES (?,?,'NOTE',?) RETURNING id
                """, Long.class, conversation, origin, FACT);
        byte[] original = samplePdf();
        String hash = db.queryForObject("SELECT encode(sha256(?),'hex')", String.class, original);
        long file = file(db, conversation, "紫藤样本.pdf", hash, original);
        long otherFile = file(db, otherConversation, "另一位学生的紫藤样本.pdf", hash, original);
        for (long account : List.of(owner, other)) {
            db.update("""
                    INSERT INTO mentor_document_ocr(account_id,sha256,status,attempt,available_at,body)
                    VALUES (?,?,'READY',1,now(),'VioletFixtureOCR')
                    """, account, hash);
        }
        resume(db, owner, 2, "VioletFixtureResume");
        resume(db, owner, 3, "橙色样本");
        var citations = List.of(
                new MentorMemory.Source("S1", "主对话中的原始留言", MentorPublicSources.messagePath(origin), FACT),
                new MentorMemory.Source("S2", "紫藤样本.pdf", "/api/mentor/files/" + file, "VioletFixtureOCR"),
                new MentorMemory.Source("S3", "简历第 2 版", "/resume/final?version=2", "VioletFixtureResume"));
        String sources = tools.jackson.databind.json.JsonMapper.builder().build().writeValueAsString(citations);
        long cached = turn(db, conversation, "之前的样本叫什么？", FACT, sources);
        turn(db, conversation, "保留这个橙色样本", "好的", "[]");
        turn(db, otherConversation, FACT, "其他学生的样本", "[]");
        var scope = new ForgetRequestService.Scope(List.of(note), List.of(origin, cached), List.of(file), List.of(2L));
        return new Fixture(owner, conversation, otherConversation, origin, cached, note, file, otherFile, hash, password,
                new ChatForgetAccess.Grant(REQUEST, scope));
    }

    private static byte[] samplePdf() {
        try (var document = new org.apache.pdfbox.pdmodel.PDDocument();
             var output = new java.io.ByteArrayOutputStream()) {
            var page = new org.apache.pdfbox.pdmodel.PDPage();
            document.addPage(page);
            var scan = new java.awt.image.BufferedImage(400, 64, java.awt.image.BufferedImage.TYPE_BYTE_GRAY);
            var text = scan.createGraphics();
            try {
                text.setColor(java.awt.Color.WHITE);
                text.fillRect(0, 0, scan.getWidth(), scan.getHeight());
                text.setColor(java.awt.Color.BLACK);
                text.setFont(new java.awt.Font("SansSerif", java.awt.Font.PLAIN, 24));
                text.drawString("VioletFixtureOCR", 16, 40);
            } finally {
                text.dispose();
            }
            try (var content = new org.apache.pdfbox.pdmodel.PDPageContentStream(document, page)) {
                content.drawImage(org.apache.pdfbox.pdmodel.graphics.image.LosslessFactory.createFromImage(document, scan),
                        30, 670, 400, 64);
            }
            document.save(output);
            return output.toByteArray();
        } catch (java.io.IOException error) {
            throw new java.io.UncheckedIOException(error);
        }
    }

    private static long file(JdbcTemplate db, long conversation, String name, String hash, byte[] bytes) {
        return db.queryForObject("""
                INSERT INTO mentor_files(conversation_id,request_id,file_name,content_type,sha256,extracted_text,file_bytes)
                VALUES (?,gen_random_uuid(),?,'application/pdf',?,'',?) RETURNING id
                """, Long.class, conversation, name, hash, bytes);
    }

    private static long account(JdbcTemplate db, String email, String hash) {
        return db.queryForObject("""
                INSERT INTO accounts(email,display_name,password_hash,role) VALUES (?,'合成学生',?,'STUDENT') RETURNING id
                """, Long.class, email, hash);
    }

    private static void resume(JdbcTemplate db, long account, int version, String name) {
        db.update("""
                INSERT INTO resume_versions(account_id,version,draft_revision,content)
                VALUES (?,?,?,jsonb_build_object('profile',jsonb_build_object('name',?::text,'email','','phone',''),
                    'education',jsonb_build_object('school','合成学校','major','','degree','','graduation',''),
                    'experiences','[]'::jsonb,'skills','[]'::jsonb))
                """, account, version, version, name);
    }

    private static long conversation(JdbcTemplate db, long owner) {
        resume(db, owner, 1, "起始样本");
        return db.queryForObject("""
                INSERT INTO mentor_main_conversations(account_id,first_resume_version,career_onboarding_required)
                VALUES (?,1,false) RETURNING id
                """, Long.class, owner);
    }

    private static long turn(JdbcTemplate db, long conversation, String question, String reply, String sources) {
        return db.queryForObject("""
                INSERT INTO mentor_turns(conversation_id,request_id,student_message,mentor_reply,status,attempt,sources)
                VALUES (?,gen_random_uuid(),?,?,'COMPLETED',1,?::jsonb) RETURNING id
                """, Long.class, conversation, question, reply, sources);
    }

    public static void main(String[] args) throws Exception {
        try (var db = EmbeddedPostgres.start(); var context = start(db)) {
            int port = ((ServletWebServerApplicationContext) context).getWebServer().getPort();
            var fixture = context.getBean(Fixture.class);
            System.out.printf("""
                    在 web 目录执行 FIELDWARD_API_PORT=%d npm run dev
                    使用 %s 登录，临时密码为 %s
                    在 Mentor 主对话发送「%s」，查看范围后选择确认或取消。Ctrl+C 结束本次演示。
                    %n""", port, EMAIL, fixture.password(), REQUEST);
            new java.util.concurrent.CountDownLatch(1).await();
        }
    }
}
