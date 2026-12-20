package com.ebook.bookforest.domain.user.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.then;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;

import com.ebook.bookforest.domain.user.client.SocialUnlinkClient;
import com.ebook.bookforest.domain.user.client.SocialUnlinkClientRegistry;
import com.ebook.bookforest.domain.user.client.SocialUnlinkCommand;
import com.ebook.bookforest.domain.user.crypto.OAuthTokenCipher;
import com.ebook.bookforest.domain.user.entity.SocialUnlinkTask;
import com.ebook.bookforest.domain.user.enums.SocialProvider;
import com.ebook.bookforest.domain.user.enums.SocialUnlinkStatus;
import com.ebook.bookforest.domain.user.repository.SocialUnlinkTaskRepository;
import com.ebook.bookforest.support.MySqlDataJpaTest;
import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 소셜 연동 해제 작업의 동시 처리 검증
 * 여러 서버가 같은 작업을 동시에 처리하는 상황을 스레드로 재현, 작업 선점의 비관적 락은 실제 DB에서만 확인 가능
 * 각 스레드가 커밋된 작업을 읽어야 하므로 테스트 메서드의 롤백 트랜잭션을 끔
 */
@MySqlDataJpaTest
@Import({SocialUnlinkTaskProcessor.class, SocialUnlinkTaskStateService.class})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class SocialUnlinkTaskProcessorIntegrationTest {

    private static final int CONCURRENT_WORKER_COUNT = 8;
    private static final long WORKER_TIMEOUT_SECONDS = 30;

    @Autowired
    private SocialUnlinkTaskProcessor processor;

    @Autowired
    private SocialUnlinkTaskRepository taskRepository;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @MockitoBean
    private SocialUnlinkClientRegistry clientRegistry;

    @MockitoBean
    private OAuthTokenCipher tokenCipher;

    private final SocialUnlinkClient client = mock(SocialUnlinkClient.class);

    @BeforeEach
    void setUp() {
        deleteTasks();
    }

    @AfterEach
    void tearDown() {
        deleteTasks();
    }

    @Test
    @DisplayName("같은 작업을 여러 처리기가 동시에 실행해도 외부 연동 해제는 한 번만 호출하고 성공 처리")
    void processCallsUnlinkOnceWhenWorkersRunConcurrently() throws InterruptedException {
        // given
        Long taskId = taskRepository.save(SocialUnlinkTask.createPending(
            SocialProvider.KAKAO,
            "kakao-user-1",
            null,
            null,
            LocalDateTime.now().minusMinutes(1)
        )).getId();
        given(clientRegistry.getClient(SocialProvider.KAKAO)).willReturn(client);

        // when
        List<Throwable> failures = runConcurrently(() -> processor.process(taskId));

        // then
        assertThat(failures).isEmpty();
        then(client).should(times(1)).unlink(any(SocialUnlinkCommand.class));
        assertThat(taskRepository.findById(taskId))
            .get()
            .extracting(SocialUnlinkTask::getStatus)
            .isEqualTo(SocialUnlinkStatus.SUCCEEDED);
    }

    /** 작업을 여러 스레드에서 같은 시점에 시작, 스레드에서 던진 예외 목록 반환 */
    private List<Throwable> runConcurrently(Runnable work) throws InterruptedException {
        ExecutorService executor = Executors.newFixedThreadPool(CONCURRENT_WORKER_COUNT);
        CountDownLatch ready = new CountDownLatch(CONCURRENT_WORKER_COUNT);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(CONCURRENT_WORKER_COUNT);
        List<Throwable> failures = new CopyOnWriteArrayList<>();

        for (int i = 0; i < CONCURRENT_WORKER_COUNT; i++) {
            executor.execute(() -> {
                ready.countDown();
                try {
                    start.await();
                    work.run();
                } catch (Throwable throwable) {
                    failures.add(throwable);
                } finally {
                    done.countDown();
                }
            });
        }

        ready.await();
        start.countDown();
        boolean finished = done.await(WORKER_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        executor.shutdownNow();

        assertThat(finished).isTrue();
        return failures;
    }

    private void deleteTasks() {
        jdbcTemplate.update("delete from social_unlink_task");
    }
}
