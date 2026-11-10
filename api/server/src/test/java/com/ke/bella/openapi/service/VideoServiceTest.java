package com.ke.bella.openapi.service;

import com.ke.bella.openapi.protocol.video.VideoJob;
import com.ke.bella.queue.QueueClient;
import com.ke.bella.openapi.protocol.AdaptorManager;
import com.ke.bella.openapi.protocol.video.VideoAdaptor;
import com.ke.bella.openapi.protocol.video.VideoProperty;
import com.ke.bella.openapi.protocol.video.HuoshanProperty;
import com.ke.bella.openapi.tables.pojos.ChannelDB;
import com.ke.bella.openapi.common.exception.ResourceNotFoundException;
import com.ke.bella.openapi.worker.processor.VideoTaskProcessor;
import com.theokanning.openai.queue.Task;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.MockitoJUnitRunner;

import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.eq;
import static org.mockito.Mockito.any;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.doThrow;
import org.mockito.InOrder;

@RunWith(MockitoJUnitRunner.class)
public class VideoServiceTest {

    @InjectMocks
    private VideoService videoService;

    @Mock
    private QueueClient queueClient;

    @Mock
    private ChannelService channelService;

    @Mock
    private AdaptorManager adaptorManager;

    @Mock
    private VideoAdaptor<VideoProperty> videoAdaptor;

    @Test
    public void queryVideoJobPrefersChannelVideoIdFromTaskResult() {
        Task task = taskWithResult("task-1", "running", "vendor-id-from-task");
        when(queueClient.getTaskDetail("task-1", "api-key")).thenReturn(task);

        assertThat(videoService.queryVideoJob("task-1", "api-key").getChannelVideoId())
                .isEqualTo("vendor-id-from-task");

        verify(queueClient, never()).getTaskByTraceId(
                VideoTaskProcessor.CREATED_VENDOR_VIDEO_QUEUE, "task-1", "api-key");
    }

    @Test
    public void queryVideoJobReadsChannelVideoIdFromPollTaskTrace() {
        Task task = taskWithResult("task-1", "queued", null);
        Task pollTask = org.mockito.Mockito.mock(Task.class);
        Map<String, Object> pollData = new HashMap<>();
        pollData.put("channelVideoId", "vendor-id-from-poll-task");
        when(pollTask.getData()).thenReturn(pollData);
        when(queueClient.getTaskDetail("task-1", "api-key")).thenReturn(task);
        when(queueClient.getTaskByTraceId(
                VideoTaskProcessor.CREATED_VENDOR_VIDEO_QUEUE, "task-1", "api-key"))
                .thenReturn(pollTask);

        assertThat(videoService.queryVideoJob("task-1", "api-key").getChannelVideoId())
                .isEqualTo("vendor-id-from-poll-task");

        verify(queueClient).getTaskByTraceId(
                VideoTaskProcessor.CREATED_VENDOR_VIDEO_QUEUE, "task-1", "api-key");
    }

    @Test
    public void cancelVideoJobCancelsWaitingTask() {
        Task task = taskWithResult("task-1", "waiting", null);
        when(queueClient.getTaskDetail("task-1", "api-key")).thenReturn(task);

        assertThat(videoService.cancelVideoJob("task-1", "api-key")).isEqualTo("task-1");
        verify(queueClient).cancelTask("task-1", "api-key");
    }

    @Test
    public void cancelVideoJobIsIdempotentForCancelledTask() {
        Task task = taskWithResult("task-1", "cancelled", null);
        when(queueClient.getTaskDetail("task-1", "api-key")).thenReturn(task);

        assertThat(videoService.cancelVideoJob("task-1", "api-key")).isEqualTo("task-1");
        verify(queueClient, never()).cancelTask("task-1", "api-key");
    }

    @Test
    public void cancelVideoJobRejectsMissingTask() {
        when(queueClient.getTaskDetail("missing", "api-key")).thenReturn(null);

        org.junit.Assert.assertThrows(ResourceNotFoundException.class,
                () -> videoService.cancelVideoJob("missing", "api-key"));
    }

    @Test
    public void cancelVideoJobRejectsCompletedTask() {
        Task task = taskWithResult("task-1", "succeeded", null);
        when(queueClient.getTaskDetail("task-1", "api-key")).thenReturn(task);

        org.junit.Assert.assertThrows(RuntimeException.class,
                () -> videoService.cancelVideoJob("task-1", "api-key"));
        verify(queueClient, never()).cancelTask("task-1", "api-key");
    }

    @Test
    public void cancelVideoJobCancelsQueuedProviderTaskBeforeQueueTask() {
        Task task = taskWithResult("task-1", "queued", null);
        Task pollTask = org.mockito.Mockito.mock(Task.class);
        Map<String, Object> data = new HashMap<>();
        data.put("channelCode", "channel-1");
        data.put("channelVideoId", "vendor-1");
        when(task.getStatus()).thenReturn("queued");
        when(queueClient.getTaskDetail("task-1", "api-key")).thenReturn(task);
        when(queueClient.getTaskByTraceId(VideoTaskProcessor.CREATED_VENDOR_VIDEO_QUEUE, "task-1", "api-key"))
                .thenReturn(pollTask);
        when(pollTask.getData()).thenReturn(data);
        ChannelDB channel = new ChannelDB();
        channel.setChannelCode("channel-1");
        channel.setProtocol("HuoshanVideo");
        channel.setUrl("https://video.example");
        channel.setChannelInfo("{}");
        when(channelService.getOne("channel-1")).thenReturn(channel);
        when(adaptorManager.getProtocolAdaptor(VideoJob.ENDPOINT, "HuoshanVideo")).thenReturn(videoAdaptor);
        when(videoAdaptor.getPropertyClass()).thenReturn((Class) HuoshanProperty.class);
        when(videoAdaptor.cancelVideoTask(eq("vendor-1"), eq("https://video.example"), any())).thenReturn(true);

        assertThat(videoService.cancelVideoJob("task-1", "api-key")).isEqualTo("task-1");
        InOrder order = inOrder(videoAdaptor, queueClient);
        order.verify(videoAdaptor).cancelVideoTask(eq("vendor-1"), eq("https://video.example"), any());
        order.verify(queueClient).cancelTask("task-1", "api-key");
    }

    @Test
    public void cancelVideoJobDoesNotCancelQueueWhenProviderRejectsCancellation() {
        Task task = taskWithResult("task-1", "queued", null);
        Task pollTask = providerPollTask();
        stubQueuedCancellation(task, pollTask);
        when(videoAdaptor.cancelVideoTask(eq("vendor-1"), eq("https://video.example"), any())).thenReturn(false);

        org.junit.Assert.assertThrows(RuntimeException.class,
                () -> videoService.cancelVideoJob("task-1", "api-key"));
        verify(queueClient, never()).cancelTask("task-1", "api-key");
    }

    @Test
    public void cancelVideoJobDoesNotCancelQueueWhenProviderFails() {
        Task task = taskWithResult("task-1", "queued", null);
        Task pollTask = providerPollTask();
        stubQueuedCancellation(task, pollTask);
        doThrow(new RuntimeException("provider unavailable"))
                .when(videoAdaptor).cancelVideoTask(eq("vendor-1"), eq("https://video.example"), any());

        org.junit.Assert.assertThrows(RuntimeException.class,
                () -> videoService.cancelVideoJob("task-1", "api-key"));
        verify(queueClient, never()).cancelTask("task-1", "api-key");
    }

    @Test
    public void cancelVideoJobRejectsQueuedTaskWithoutProviderContext() {
        Task task = taskWithResult("task-1", "queued", null);
        when(queueClient.getTaskDetail("task-1", "api-key")).thenReturn(task);
        when(queueClient.getTaskByTraceId(VideoTaskProcessor.CREATED_VENDOR_VIDEO_QUEUE, "task-1", "api-key"))
                .thenReturn(null);

        org.junit.Assert.assertThrows(RuntimeException.class,
                () -> videoService.cancelVideoJob("task-1", "api-key"));
        verify(queueClient, never()).cancelTask("task-1", "api-key");
    }

    @Test
    public void cancelVideoJobRejectsProviderWithoutCancellationSupport() {
        Task task = taskWithResult("task-1", "queued", null);
        Task pollTask = providerPollTask();
        stubQueuedCancellation(task, pollTask);
        when(adaptorManager.getProtocolAdaptor(VideoJob.ENDPOINT, "HuoshanVideo")).thenReturn(null);

        org.junit.Assert.assertThrows(RuntimeException.class,
                () -> videoService.cancelVideoJob("task-1", "api-key"));
        verify(queueClient, never()).cancelTask("task-1", "api-key");
    }

    private Task providerPollTask() {
        Task pollTask = org.mockito.Mockito.mock(Task.class);
        Map<String, Object> data = new HashMap<>();
        data.put("channelCode", "channel-1");
        data.put("channelVideoId", "vendor-1");
        when(pollTask.getData()).thenReturn(data);
        return pollTask;
    }

    private void stubQueuedCancellation(Task task, Task pollTask) {
        when(queueClient.getTaskDetail("task-1", "api-key")).thenReturn(task);
        when(queueClient.getTaskByTraceId(VideoTaskProcessor.CREATED_VENDOR_VIDEO_QUEUE, "task-1", "api-key"))
                .thenReturn(pollTask);
        ChannelDB channel = new ChannelDB();
        channel.setChannelCode("channel-1");
        channel.setProtocol("HuoshanVideo");
        channel.setUrl("https://video.example");
        channel.setChannelInfo("{}");
        when(channelService.getOne("channel-1")).thenReturn(channel);
        when(adaptorManager.getProtocolAdaptor(VideoJob.ENDPOINT, "HuoshanVideo")).thenReturn(videoAdaptor);
        when(videoAdaptor.getPropertyClass()).thenReturn((Class) HuoshanProperty.class);
    }

    private Task taskWithResult(String taskId, String status, String channelVideoId) {
        Task task = org.mockito.Mockito.mock(Task.class);
        when(task.getTaskId()).thenReturn(taskId);
        when(task.getStatus()).thenReturn(status);
        when(task.getData()).thenReturn(Collections.emptyMap());

        Map<String, Object> body = new HashMap<>();
        if(channelVideoId != null) {
            body.put("channelVideoId", channelVideoId);
        }
        Map<String, Object> result = new HashMap<>();
        result.put("body", body);
        when(task.getResult()).thenReturn(result);
        return task;
    }
}
