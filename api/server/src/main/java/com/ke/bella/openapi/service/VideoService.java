package com.ke.bella.openapi.service;

import com.ke.bella.openapi.common.exception.ResourceNotFoundException;
import com.ke.bella.openapi.common.exception.BellaException;
import com.ke.bella.openapi.protocol.AdaptorManager;
import com.ke.bella.openapi.protocol.OpenapiResponse.OpenapiError;
import com.ke.bella.openapi.protocol.video.VideoAdaptor;
import com.ke.bella.openapi.protocol.video.VideoCreateRequest;
import com.ke.bella.openapi.protocol.video.VideoJob;
import com.ke.bella.openapi.protocol.video.VideoProperty;
import com.ke.bella.openapi.protocol.video.VideoUsage;
import com.ke.bella.openapi.utils.JacksonUtils;
import com.ke.bella.openapi.worker.processor.VideoTaskProcessor;
import com.ke.bella.queue.QueueClient;
import com.ke.bella.openapi.tables.pojos.ChannelDB;
import com.theokanning.openai.queue.Put;
import com.theokanning.openai.queue.Task;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.apache.commons.collections4.MapUtils;
import org.apache.commons.lang3.StringUtils;

import javax.annotation.Resource;
import java.util.Map;

@Component
@Slf4j
public class VideoService {

    @Resource
    private QueueClient queueClient;
    @Resource
    private ChannelService channelService;
    @Resource
    private AdaptorManager adaptorManager;

    public VideoJob createVideoJob(VideoCreateRequest request, String apikey) {
        String model = request.getModel();

        Put put = Put.builder()
                .data(JacksonUtils.toMap(request))
                .level(1)
                .endpoint(VideoJob.ENDPOINT)
                .build();

        Task task = queueClient.put(put, apikey);
        String taskId = task.getTaskId();

        log.info("[VideoJob] Created via Bella Queue: taskId={}, model={}",
                taskId, model);

        VideoJob videoJob = new VideoJob();
        videoJob.setId(taskId);
        videoJob.setModel(model);
        videoJob.setStatus(VideoJob.Status.queued.name());
        videoJob.setPrompt(request.getPrompt());
        videoJob.setSeconds(request.getSeconds());
        videoJob.setSize(request.getSize());
        return videoJob;
    }

    public VideoJob queryVideoJob(String taskId, String apikey) {
        Task task = queueClient.getTaskDetail(taskId, apikey);
        if(task == null) {
            return null;
        }
        return mapTaskToVideoJob(task, apikey);
    }

    public String cancelVideoJob(String taskId, String apikey) {
        Task task = queueClient.getTaskDetail(taskId, apikey);
        if(task == null) {
            throw new ResourceNotFoundException("video not found: " + taskId);
        }

        String status = task.getStatus();
        switch (status) {
            case "cancelled":
                return taskId;
            case "waiting":
                queueClient.cancelTask(taskId, apikey);
                return taskId;
            case "queued":
                cancelQueuedVideoJob(taskId, apikey);
                return taskId;
            default:
                throw cancelException("cancel_not_allowed", "Video task cannot be cancelled in status: " + status);
        }
    }

    @SuppressWarnings("unchecked")
    private void cancelQueuedVideoJob(String taskId, String apikey) {
        Task pollTask = queueClient.getTaskByTraceId(VideoTaskProcessor.CREATED_VENDOR_VIDEO_QUEUE, taskId, apikey);
        if(pollTask == null || pollTask.getData() == null) {
            throw cancelException("cancel_context_unavailable", "Video cancellation context is unavailable");
        }

        String channelCode = MapUtils.getString(pollTask.getData(), "channelCode");
        String channelVideoId = MapUtils.getString(pollTask.getData(), "channelVideoId");
        if(StringUtils.isBlank(channelCode) || StringUtils.isBlank(channelVideoId)) {
            throw cancelException("cancel_context_unavailable", "Video cancellation context is incomplete");
        }

        ChannelDB channel = channelService.getOne(channelCode);
        if(channel == null) {
            throw cancelException("cancel_context_unavailable", "Video channel not found: " + channelCode);
        }

        VideoAdaptor<VideoProperty> adaptor = (VideoAdaptor<VideoProperty>) adaptorManager.getProtocolAdaptor(VideoJob.ENDPOINT, channel.getProtocol());
        if(adaptor == null) {
            throw cancelException("cancel_unsupported", "Video cancellation is not supported by provider: " + channel.getProtocol());
        }
        VideoProperty property = (VideoProperty) JacksonUtils.deserialize(channel.getChannelInfo(), (Class) adaptor.getPropertyClass());
        try {
            if(!adaptor.cancelVideoTask(channelVideoId, channel.getUrl(), property)) {
                throw cancelException("cancel_failed", "Provider did not cancel video task");
            }
        } catch (UnsupportedOperationException e) {
            throw cancelException("cancel_unsupported", e.getMessage());
        }
        queueClient.cancelTask(taskId, apikey);
    }

    private BellaException cancelException(String code, String message) {
        return BellaException.fromResponse(409, code + ": " + message);
    }

    @SuppressWarnings("unchecked")
    private VideoJob mapTaskToVideoJob(Task task, String apikey) {
        VideoJob videoJob = new VideoJob();
        videoJob.setId(task.getTaskId());

        String status = task.getStatus();
        if("running".equals(status)) {
            status = VideoJob.Status.processing.name();
        } else if("pending".equals(status)) {
            status = VideoJob.Status.queued.name();
        }
        videoJob.setStatus(status);

        Map<String, Object> data = task.getData();
        if(data != null) {
            videoJob.setModel((String) data.get("model"));
            videoJob.setPrompt((String) data.get("prompt"));
            if(data.get("seconds") != null) {
                videoJob.setSeconds(String.valueOf(data.get("seconds")));
            }
            if(data.get("size") != null) {
                videoJob.setSize((String) data.get("size"));
            }
        }

        Object result = task.getResult();
        if(result instanceof Map) {
            Map<String, Object> resultMap = (Map<String, Object>) result;
            Object body = resultMap.get("body");
            if(body instanceof Map) {
                applyResult(videoJob, (Map<String, Object>) body);
            }
        }

        if(videoJob.getChannelVideoId() == null && "queued".equals(task.getStatus())) {
            Task pollTask = queueClient.getTaskByTraceId(VideoTaskProcessor.CREATED_VENDOR_VIDEO_QUEUE, task.getTaskId(), apikey);
            if(pollTask != null && pollTask.getData() != null) {
                Object channelVideoId = pollTask.getData().get("channelVideoId");
                if(channelVideoId != null) {
                    videoJob.setChannelVideoId(String.valueOf(channelVideoId));
                }
            }
        }

        return videoJob;
    }

    @SuppressWarnings("unchecked")
    private void applyResult(VideoJob videoJob, Map<String, Object> result) {
        if(result.get("status") != null) {
            videoJob.setStatus(String.valueOf(result.get("status")));
        }
        if(result.get("channelVideoId") != null) {
            videoJob.setChannelVideoId(String.valueOf(result.get("channelVideoId")));
        }
        if(result.get("boundFileId") != null) {
            videoJob.setBoundFileId(String.valueOf(result.get("boundFileId")));
        }
        if(result.get("usage") != null) {
            videoJob.setUsage(toVideoUsage(result.get("usage")));
        }
        if(result.get("actualSeconds") != null) {
            videoJob.setActualSeconds(toDouble(result.get("actualSeconds")));
        }
        if(result.get("size") != null) {
            videoJob.setSize(String.valueOf(result.get("size")));
        }
        Object error = result.get("error");
        if(error instanceof Map) {
            videoJob.setError(JacksonUtils.convertValue((Map<String, Object>) error, OpenapiError.class));
        }
    }

    @SuppressWarnings("unchecked")
    private VideoUsage toVideoUsage(Object usage) {
        if(usage instanceof VideoUsage) {
            return (VideoUsage) usage;
        }
        if(usage instanceof Map) {
            return JacksonUtils.convertValue((Map<String, Object>) usage, VideoUsage.class);
        }
        return null;
    }

    private Double toDouble(Object value) {
        if(value instanceof Number) {
            return ((Number) value).doubleValue();
        }
        try {
            return Double.valueOf(String.valueOf(value));
        } catch (NumberFormatException e) {
            log.warn("Invalid video actualSeconds: {}", value);
            return null;
        }
    }
}
