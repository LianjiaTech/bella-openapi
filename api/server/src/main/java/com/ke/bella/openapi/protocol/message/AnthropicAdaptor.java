package com.ke.bella.openapi.protocol.message;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import org.apache.commons.collections4.MapUtils;
import org.springframework.stereotype.Component;

import com.ke.bella.openapi.EndpointContext;
import com.ke.bella.openapi.EndpointProcessData;
import com.ke.bella.openapi.common.exception.BellaException;
import com.ke.bella.openapi.protocol.BellaEventSourceListener;
import com.ke.bella.openapi.protocol.Callbacks;
import com.ke.bella.openapi.protocol.SessionIdService;
import com.ke.bella.openapi.protocol.completion.AnthropicProperty;
import com.ke.bella.openapi.protocol.completion.CompletionResponse;
import com.ke.bella.openapi.protocol.completion.StreamCompletionResponse;
import com.ke.bella.openapi.utils.HttpUtils;
import com.ke.bella.openapi.utils.JacksonUtils;

import lombok.extern.slf4j.Slf4j;
import okhttp3.MediaType;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.sse.EventSource;

@Slf4j
@Component("AnthropicMessage")
public class AnthropicAdaptor implements MessageDelegator<AnthropicProperty> {

    private final Callbacks.ChannelErrorCallback<MessageResponse> errorCallback = (errorResponse, res) -> {
        if(errorResponse != null && errorResponse.getError() != null) {
            throw new BellaException.ChannelException(res.code(), errorResponse.getError().getMessage());
        }
        throw new BellaException.ChannelException(res.code(), res.message());
    };

    @Override
    public String getDescription() {
        return "Anthropic协议适配器";
    }

    @Override
    public Class<?> getPropertyClass() {
        return AnthropicProperty.class;
    }

    @Override
    public MessageResponse createMessages(MessageRequest request, String url, AnthropicProperty property) {
        return createMessages(request, url, property, null);
    }

    @Override
    public MessageResponse createMessages(MessageRequest request, String url, AnthropicProperty property,
            Callbacks.HttpDelegator delegator) {
        request.setModel(property.getDeployName());
        request.setStream(false);

        if(request.getMaxTokens() == null) {
            request.setMaxTokens(property.getDefaultMaxToken());
        }

        if(delegator != null) {
            return delegator.request(request, MessageResponse.class, errorCallback);
        }

        byte[] requestBytes = JacksonUtils.toByte(request);
        clearLargeData(request);

        Request httpRequest = buildHttpRequest(requestBytes, url, property);

        MessageResponse response = HttpUtils.httpRequest(httpRequest, MessageResponse.class, errorCallback);

        EndpointContext.getProcessData().setResponse(TransferToCompletionsUtils.convertResponse(response));

        return response;
    }

    @Override
    public void streamMessages(MessageRequest request, String url, AnthropicProperty property,
            Callbacks.StreamCompletionCallback callback) {
        streamMessages(request, url, property, callback, null);
    }

    @Override
    public void streamMessages(MessageRequest request, String url, AnthropicProperty property,
            Callbacks.StreamCompletionCallback callback, Callbacks.StreamDelegator delegator) {
        EndpointProcessData processData = EndpointContext.getProcessData();
        boolean nativeSend = endpoint().equals(processData.getEndpoint());
        processData.setNativeSend(nativeSend);
        String originalModel = request.getModel();
        AnthropicStreamListener listener = new AnthropicStreamListener(callback, originalModel, nativeSend, processData);

        request.setModel(property.getDeployName());
        request.setStream(true);
        if(request.getMaxTokens() == null) {
            request.setMaxTokens(property.getDefaultMaxToken());
        }

        if(delegator != null) {
            delegator.request(request, listener);
            return;
        }

        byte[] requestBytes = JacksonUtils.toByte(request);
        clearLargeData(request);

        Request httpRequest = buildHttpRequest(requestBytes, url, property);
        HttpUtils.streamRequest(httpRequest, listener);
    }

    private Request buildHttpRequest(byte[] requestBytes, String url, AnthropicProperty property) {
        String anthropicVersion = property.getAnthropicVersion() != null ? property.getAnthropicVersion() : "2023-06-01";

        Request.Builder builder = new Request.Builder()
                .url(url)
                .addHeader("x-api-key", property.getAuth().getApiKey())
                .addHeader("anthropic-version", anthropicVersion)
                .addHeader("Content-Type", "application/json")
                .post(RequestBody.create(MediaType.parse("application/json"), requestBytes));

        if(MapUtils.isNotEmpty(property.getExtraHeaders())) {
            property.getExtraHeaders().forEach(builder::addHeader);
        }
        SessionIdService.inject(builder, property);

        return builder.build();
    }

    static class AnthropicStreamListener extends BellaEventSourceListener {
        private final Callbacks.StreamCompletionCallback callback;
        private final EndpointProcessData processData;
        private final String originalModel;
        private final boolean nativeSend;

        private boolean isFirst = true;
        private boolean completed = false;
        private String id = UUID.randomUUID().toString();
        private MessageResponse.Usage usage;
        private final AtomicInteger toolNum = new AtomicInteger(0);
        private final Map<Integer, Integer> toolIndexes = new HashMap<>();

        public AnthropicStreamListener(Callbacks.StreamCompletionCallback callback,
                String originalModel,
                boolean nativeSend) {
            this(callback, originalModel, nativeSend, null);
        }

        public AnthropicStreamListener(Callbacks.StreamCompletionCallback callback,
                String originalModel,
                boolean nativeSend,
                EndpointProcessData processData) {
            this.callback = callback;
            this.originalModel = originalModel;
            this.nativeSend = nativeSend;
            this.processData = processData;
        }

        @Override
        public void onOpen(EventSource eventSource, Response response) {
            callback.onOpen();
            super.onOpen(eventSource, response);
        }

        @Override
        public void onEvent(EventSource eventSource, String eventId, String type, String msg) {
            if(completed) {
                return;
            }

            if(isFirst) {
                isFirst = false;
            }

            if("[DONE]".equals(msg)) {
                complete();
                return;
            }

            StreamMessageResponse response = JacksonUtils.deserialize(msg, StreamMessageResponse.class);

            if(response == null) {
                log.warn("deserialized response is null, skipping event: {}", msg);
                return;
            }

            if("message_start".equals(response.getType()) && response.getMessage() != null) {
                id = response.getMessage().getId();
                usage = response.getMessage().getUsage();
                if(processData != null && org.apache.commons.lang3.StringUtils.isNotBlank(id)) {
                    processData.setChannelRequestId(id);
                }
                CompletionResponse converted = TransferToCompletionsUtils.convertResponse(response.getMessage());
                callback.onMessageStart(StreamCompletionResponse.builder()
                        .id(id)
                        .model(response.getMessage().getModel())
                        .usage(converted == null ? null : converted.getUsage())
                        .build());
                if(nativeSend) {
                    callback.send(response);
                }
                return;
            }

            if("message_stop".equals(response.getType())) {
                if(nativeSend) {
                    callback.send(response);
                }
                complete();
                return;
            }

            if(nativeSend) {
                callback.send(response);
            }
            StreamCompletionResponse openaiResponse = TransferToCompletionsUtils.convertStreamResponse(
                    response, originalModel, id, toolNum, toolIndexes, usage);
            if(openaiResponse != null) {
                callback.callback(openaiResponse);
            }
        }

        private void complete() {
            if(completed) {
                return;
            }
            completed = true;
            callback.done();
        }

        @Override
        public void onClosed(EventSource eventSource) {
            callback.finish();
        }

        @Override
        public void onFailure(EventSource eventSource, Throwable t, Response response) {
            BellaException exception;
            try {
                if(t == null) {
                    exception = convertToException(response);
                } else {
                    exception = BellaException.fromException(t);
                }
            } catch (Exception e) {
                exception = BellaException.fromException(e);
            }

            if(connectionInitFuture.isDone()) {
                callback.finish(exception);
            } else {
                connectionInitFuture.completeExceptionally(exception);
            }
        }

        protected BellaException convertToException(Response response) {
            try {
                String msg = response.body().string();
                return new BellaException.ChannelException(response.code(), msg);
            } catch (Exception e) {
                log.warn(e.getMessage(), e);
                return new BellaException.ChannelException(response.code(), response.message());
            }
        }
    }
}
