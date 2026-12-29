package io.miragon.training.process;

import io.miragon.training.adapter.process.MembershipProcessApi;
import org.cibseven.bpm.engine.ExternalTaskService;
import org.cibseven.bpm.engine.ManagementService;
import org.cibseven.bpm.engine.ProcessEngine;
import org.cibseven.bpm.engine.ProcessEngineConfiguration;
import org.cibseven.bpm.engine.externaltask.LockedExternalTask;
import org.cibseven.bpm.engine.impl.cfg.ProcessEngineConfigurationImpl;
import org.cibseven.bpm.engine.impl.cmd.CompleteExternalTaskCmd;
import org.cibseven.bpm.engine.impl.interceptor.CommandExecutor;
import org.cibseven.bpm.engine.runtime.Job;
import org.cibseven.bpm.engine.runtime.ProcessInstance;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeoutException;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Process test for the parallel "Send Welcome Mail" / "Notify community" branches.
 *
 * <p>Both branches are external tasks whose workers finish at about the same time. If completing a
 * task also enters the parallel join, both transactions update the same process instance and one of
 * them fails with an {@code OptimisticLockingException}. Its external task then stays locked, and
 * once the lock expires the worker fetches it again: the welcome mail goes out a second time. This
 * test forces exactly that overlap and runs on a plain in-memory engine without the worker library,
 * so nothing polls the external tasks behind the test's back.
 */
class NotificationJoinProcessTest {

    private static final String WORKER_ID = "notification-join-test";
    private static final long LOCK_DURATION_MILLIS = 60_000;

    private static ProcessEngine processEngine;

    @BeforeAll
    static void startEngineAndDeployMembershipProcess() {
        processEngine = ProcessEngineConfiguration.createStandaloneInMemProcessEngineConfiguration()
                .setProcessEngineName("notification-join-test")
                .setJdbcUrl("jdbc:h2:mem:notification-join-test;DB_CLOSE_DELAY=-1")
                .buildProcessEngine();
        processEngine.getRepositoryService().createDeployment()
                .addClasspathResource("bpmn/membership.bpmn")
                .deploy();
    }

    @AfterAll
    static void closeEngine() {
        processEngine.close();
    }

    @Test
    void concurrentlyCompletedNotificationsAreNeitherRolledBackNorRedelivered() throws Exception {
        ProcessInstance membership = startAtNotifyFork();
        List<LockedExternalTask> notificationTasks = fetchAndLockNotificationTasks();
        assertThat(notificationTasks).hasSize(2);

        List<Throwable> failedCompletions = completeConcurrently(notificationTasks);

        assertThat(failedCompletions).isEmpty();
        assertThat(externalTasks().createExternalTaskQuery().processInstanceId(membership.getId()).list())
                .as("external tasks a worker would fetch, and send its mail, again")
                .isEmpty();

        executeAllJobs(membership);
        assertThat(jobsOf(membership))
                .as("the join fires once, and the instance waits before 'Membership activated'")
                .hasSize(1);
        assertThat(processEngine.getManagementService().createJobQuery()
                .processInstanceId(membership.getId())
                .activityId(MembershipProcessApi.FlowNodes.EndEventMembershipActivated.ELEMENT_ID)
                .count())
                .isEqualTo(1);
    }

    private ProcessInstance startAtNotifyFork() {
        return processEngine.getRuntimeService()
                .createProcessInstanceByKey(MembershipProcessApi.PROCESS_ID.getValue())
                .startBeforeActivity(MembershipProcessApi.FlowNodes.GatewayNotifyFork.ELEMENT_ID)
                .setVariables(Map.of("membershipId", "membership-1", "name", "Grace"))
                .execute();
    }

    private List<LockedExternalTask> fetchAndLockNotificationTasks() {
        return externalTasks().fetchAndLock(2, WORKER_ID)
                .topic("sendWelcomeMail", LOCK_DURATION_MILLIS)
                .topic(MembershipProcessApi.FlowNodes.ServiceTaskNotifyCommunity.INSTANCE.getJobType(), LOCK_DURATION_MILLIS)
                .execute();
    }

    /**
     * Completes every task in its own transaction. All transactions run their completion before any
     * of them commits, which is the overlap two workers finishing at the same moment produce.
     */
    private List<Throwable> completeConcurrently(List<LockedExternalTask> tasks) throws InterruptedException {
        CommandExecutor commandExecutor = ((ProcessEngineConfigurationImpl) processEngine.getProcessEngineConfiguration())
                .getCommandExecutorTxRequired();
        CyclicBarrier allCompletionsExecuted = new CyclicBarrier(tasks.size());
        ExecutorService workers = Executors.newFixedThreadPool(tasks.size());
        try {
            List<Future<Void>> completions = tasks.stream()
                    .map(task -> workers.submit(() -> commandExecutor.execute(commandContext -> {
                        new CompleteExternalTaskCmd(task.getId(), WORKER_ID, Map.of(), Map.of()).execute(commandContext);
                        awaitOthers(allCompletionsExecuted);
                        return (Void) null;
                    })))
                    .toList();
            List<Throwable> failedCompletions = new ArrayList<>();
            for (Future<Void> completion : completions) {
                try {
                    completion.get(30, SECONDS);
                } catch (ExecutionException failure) {
                    failedCompletions.add(failure.getCause());
                } catch (TimeoutException timeout) {
                    failedCompletions.add(timeout);
                }
            }
            return failedCompletions;
        } finally {
            workers.shutdownNow();
        }
    }

    private static void awaitOthers(CyclicBarrier barrier) {
        try {
            barrier.await(10, SECONDS);
        } catch (Exception barrierBroken) {
            throw new IllegalStateException("the other completion did not run alongside", barrierBroken);
        }
    }

    private void executeAllJobs(ProcessInstance membership) {
        for (Job job : jobsOf(membership)) {
            processEngine.getManagementService().executeJob(job.getId());
        }
    }

    private List<Job> jobsOf(ProcessInstance membership) {
        ManagementService managementService = processEngine.getManagementService();
        return managementService.createJobQuery().processInstanceId(membership.getId()).list();
    }

    private static ExternalTaskService externalTasks() {
        return processEngine.getExternalTaskService();
    }
}
