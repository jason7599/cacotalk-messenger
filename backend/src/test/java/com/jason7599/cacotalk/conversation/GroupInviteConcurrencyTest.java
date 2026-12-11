package com.jason7599.cacotalk.conversation;

import com.jason7599.cacotalk.IntegrationTest;
import com.jason7599.cacotalk.conversation.dto.InviteMembersRequest;
import jakarta.servlet.http.Cookie;
import lombok.extern.slf4j.Slf4j;
import org.junit.jupiter.api.RepeatedTest;
import org.springframework.http.HttpStatus;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.*;

import static org.assertj.core.api.Assertions.assertThat;

@Slf4j
class GroupInviteConcurrencyTest extends IntegrationTest {

    static final int MEMBER_CAP = ConversationRules.GROUP_MAXIMUM_MEMBER_COUNT;
    static final int INIT_MEMBERS = MEMBER_CAP - 2;
    static final int REQUESTS = 10;

    long insertUser(String username) {
        return Objects.requireNonNull(jdbc.queryForObject(
                "INSERT INTO users (username, password_hash) VALUES (?, '') RETURNING id",
                Long.class, username
        ));
    }

    int memberCount(UUID conversationId) {
        return Objects.requireNonNull(jdbc.queryForObject(
                "SELECT COUNT(*) FROM conversation_members WHERE conversation_id = ?",
                Integer.class, conversationId
        ));
    }

    void addMember(UUID conversationId, long userId) {
        jdbc.update("INSERT INTO conversation_members (conversation_id, user_id) VALUES (?, ?)",
                conversationId, userId);
    }

    @RepeatedTest(50)
    void concurrentInvites_neverExceedsMemberCap() throws Exception {
        Cookie creatorSession = register("creator");
        long creatorId = Objects.requireNonNull(jdbc.queryForObject(
                "SELECT id FROM users WHERE username = 'creator'",
                Long.class
        ));

        UUID conversationId = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO conversations (id, type, group_creator_id)
                VALUES (?, 'GROUP', ?)
                """, conversationId, creatorId);

        addMember(conversationId, creatorId);

        // leave room for creator
        for (int i = 1; i < INIT_MEMBERS; i++) {
            addMember(conversationId, insertUser("member" + i));
        }

        assertThat(memberCount(conversationId)).isEqualTo(INIT_MEMBERS);

        List<Long> targets = new ArrayList<>();
        for (int i = 1; i <= REQUESTS; i++) {
            long targetId = insertUser("target" + i);
            jdbc.update("INSERT INTO contacts (user_id, contact_id) VALUES (?, ?)",
                    creatorId, targetId);
            targets.add(targetId);
        }

        CountDownLatch start = new CountDownLatch(1);
        List<Future<Integer>> futures = new ArrayList<>();

        try (ExecutorService executor = Executors.newFixedThreadPool(REQUESTS)) {
            for (long targetId : targets) {
                futures.add(executor.submit(() -> {
                    start.await();

                    return postJson(
                            "/conversations/" + conversationId + "/members",
                            new InviteMembersRequest(List.of(targetId)),
                            creatorSession
                    ).andReturn().getResponse().getStatus();
                }));
            }

            start.countDown();

            List<Integer> statuses = new ArrayList<>();
            for (Future<Integer> future : futures) {
                statuses.add(future.get(30, TimeUnit.SECONDS));
            }

            long succeeded = statuses.stream().filter(s -> s == HttpStatus.NO_CONTENT.value()).count();
            long rejected = statuses.stream().filter(s -> s == HttpStatus.BAD_REQUEST.value()).count();
            int finalCount = memberCount(conversationId);

            log.info("succeeded={}, rejected={}, finalCount={}",
                    succeeded, rejected, finalCount);

            assertThat(succeeded).isEqualTo(MEMBER_CAP - INIT_MEMBERS);
            assertThat(rejected).isEqualTo(REQUESTS - (MEMBER_CAP - INIT_MEMBERS));
            assertThat(finalCount).isEqualTo(MEMBER_CAP);
        }
    }
}
