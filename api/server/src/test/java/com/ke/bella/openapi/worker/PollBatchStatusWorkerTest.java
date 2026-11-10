package com.ke.bella.openapi.worker;

import com.ke.bella.openapi.protocol.AdaptorManager;
import com.ke.bella.openapi.protocol.batch.BatchAdaptor;
import com.ke.bella.openapi.protocol.batch.OpenAiProperty;
import com.theokanning.openai.batch.Batch;
import com.theokanning.openai.queue.Task;
import com.theokanning.openai.service.OpenAiService;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.MockitoJUnitRunner;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@RunWith(MockitoJUnitRunner.class)
public class PollBatchStatusWorkerTest {

    @Mock
    private OpenAiService openAiService;
    @Mock
    private AdaptorManager adaptorManager;
    @Mock
    private BatchAdaptor<OpenAiProperty> adaptor;

    @Before
    public void setUp() {
        when(adaptorManager.getProtocolAdaptor(eq("/v1/batches"), eq("OpenAiBatchAdaptor"), eq(BatchAdaptor.class)))
                .thenReturn(adaptor);
        when(adaptor.getPropertyClass()).thenReturn((Class) OpenAiProperty.class);
    }

    @Test
    public void resolve_completedBatch_completesSuccessfulTasks() throws Exception {
        Batch batch = completedBatch("output-file-1", null);
        when(adaptor.downloadTasks(eq("output-file-1"), any())).thenReturn(Arrays.asList(
                result("internal-task-1"), result("internal-task-2")));

        invokeResolve(task(2), batch);

        verify(adaptor).downloadTasks(eq("output-file-1"), any());
        assertCompletedTasks("internal-task-1", "internal-task-2");
    }

    @Test
    public void resolve_completedBatch_completesSuccessfulAndFailedTasks() throws Exception {
        Batch batch = completedBatch("output-file-1", "error-file-1");
        when(adaptor.downloadTasks(eq("output-file-1"), any())).thenReturn(Arrays.asList(
                result("internal-task-1"), result("internal-task-2")));
        when(adaptor.downloadTasks(eq("error-file-1"), any()))
                .thenReturn(Collections.singletonList(result("internal-task-3")));

        invokeResolve(task(3), batch);

        verify(adaptor).downloadTasks(eq("output-file-1"), any());
        verify(adaptor).downloadTasks(eq("error-file-1"), any());
        assertCompletedTasks("internal-task-1", "internal-task-2", "internal-task-3");
    }

    @Test
    public void resolve_completedBatch_completesFailedTasksWithoutOutputFile() throws Exception {
        Batch batch = completedBatch(null, "error-file-1");
        when(adaptor.downloadTasks(eq("error-file-1"), any())).thenReturn(Arrays.asList(
                result("internal-task-1"), result("internal-task-2")));

        invokeResolve(task(2), batch);

        verify(adaptor).downloadTasks(eq("error-file-1"), any());
        assertCompletedTasks("internal-task-1", "internal-task-2");
    }

    @Test
    public void resolve_inProgressBatch_doesNotDownloadOrCompleteTasks() throws Exception {
        Batch batch = batch("in_progress", "output-file-1", "error-file-1");

        invokeResolve(task(2), batch);

        verify(adaptor, never()).downloadTasks(any(), any());
        verify(openAiService, never()).completeTask(any(), any());
    }

    private Task task(int submittedTasks) {
        Task task = org.mockito.Mockito.mock(Task.class);
        Map<String, Object> data = new HashMap<>();
        data.put("batchId", "external-batch-1");
        data.put("queue", "queue-a");
        data.put("submittedTasks", submittedTasks);
        data.put("protocol", "OpenAiBatchAdaptor");
        data.put("channelUrl", "http://batch.example");
        data.put("channelInfo", "{}");
        when(task.getData()).thenReturn(data);
        return task;
    }

    private Batch completedBatch(String outputFileId, String errorFileId) {
        return batch("completed", outputFileId, errorFileId);
    }

    private Batch batch(String status, String outputFileId, String errorFileId) {
        Batch batch = org.mockito.Mockito.mock(Batch.class);
        when(batch.getStatus()).thenReturn(status);
        if("completed".equals(status)) {
            when(batch.getOutputFileId()).thenReturn(outputFileId);
            when(batch.getErrorFileId()).thenReturn(errorFileId);
        }
        return batch;
    }

    private String result(String taskId) {
        return String.format("{\"custom_id\":\"%s\",\"response\":{}}", taskId);
    }

    private void invokeResolve(Task task, Batch batch) throws Exception {
        when(adaptor.retrieveBatch(eq("external-batch-1"), eq("http://batch.example"), any())).thenReturn(batch);
        Method method = PollBatchStatusWorker.PollTask.class.getDeclaredMethod("resolve", Task.class);
        method.setAccessible(true);
        try {
            method.invoke(new PollBatchStatusWorker.PollTask(openAiService, adaptorManager), task);
        } catch (InvocationTargetException e) {
            if(e.getCause() instanceof Exception) {
                throw (Exception) e.getCause();
            }
            throw e;
        }
    }

    private void assertCompletedTasks(String... taskIds) {
        ArgumentCaptor<String> taskIdCaptor = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<Map> responseCaptor = ArgumentCaptor.forClass(Map.class);
        verify(openAiService, times(taskIds.length)).completeTask(taskIdCaptor.capture(), responseCaptor.capture());

        assertEquals(Arrays.asList(taskIds), taskIdCaptor.getAllValues());
        for(int i = 0; i < taskIds.length; i++) {
            assertEquals(taskIds[i], responseCaptor.getAllValues().get(i).get("request_id"));
        }
    }
}
