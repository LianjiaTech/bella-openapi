package com.ke.bella.openapi.protocol;

import com.ke.bella.openapi.common.exception.BellaException;
import com.ke.bella.openapi.protocol.completion.StreamCompletionResponse;
import com.ke.bella.openapi.utils.DateTimeUtils;
import com.ke.bella.openapi.utils.JacksonUtils;
import okhttp3.Response;
import okhttp3.WebSocket;
import okio.ByteString;
import org.springframework.util.Assert;

public interface Callbacks {

    @FunctionalInterface
    interface SseEventConverter<T> {
        T convert(String id, String event, String msg);
    }

    @FunctionalInterface
    interface HttpDelegator {
        <T> T request(Object req, Class<T> clazz, Callbacks.ChannelErrorCallback<T> errorCallback);
    }

    @FunctionalInterface
    interface StreamDelegator {
        void request(Object req, BellaEventSourceListener listener);
    }

    class DefaultSseConverter implements SseEventConverter<StreamCompletionResponse> {

        @Override
        public StreamCompletionResponse convert(String id, String event, String msg) {
            StreamCompletionResponse response = JacksonUtils.deserialize(msg, StreamCompletionResponse.class);
            if(response != null) {
                response.setCreated(DateTimeUtils.getCurrentSeconds());
            }
            return response;
        }
    }

    interface StreamCompletionCallback extends Callbacks {

        void onOpen();

        void callback(StreamCompletionResponse msg);

        default void onMessageStart(StreamCompletionResponse msg) {
        }

        void done();

        void finish();

        void finish(BellaException exception);

        void send(Object data);

        default boolean support() {
            return true;
        }
    }

    interface StreamCallback extends Callbacks {
    }

    interface Sender extends Callbacks {
        void send(String text);

        void send(byte[] bytes);

        void onError(Throwable e);

        void close();
    }

    interface HttpStreamTtsCallback extends StreamCallback {
        void onOpen();

        void callback(byte[] msg);

        void finish();

        void finish(BellaException exception);
    }

    interface WebSocketCallback extends StreamCallback {
        default String getUpstreamLogId() {
            return null;
        }

        default String getUpstreamConnectId() {
            return null;
        }

        void onOpen(WebSocket webSocket, Response response);

        void onMessage(WebSocket webSocket, ByteString bytes);

        void onMessage(WebSocket webSocket, String text);

        void onClosing(WebSocket webSocket, int code, String reason);

        void onClosed(WebSocket webSocket, int code, String reason);

        void onFailure(WebSocket webSocket, Throwable t, Response response);

        boolean started();
    }

    interface ChannelErrorCallback<T> {
        void callback(T channelResponse, Response httpResponse);
    }

    abstract class StreamCompletionCallbackNode implements StreamCompletionCallback {
        protected StreamCompletionCallback next;

        public StreamCompletionCallbackNode() {

        }

        @Override
        public void onOpen() {
            next.onOpen();
        }

        @Override
        public void send(Object data) {
            next.send(data);
        }

        @Override
        public void callback(StreamCompletionResponse msg) {
            try {
                if(support()) {
                    msg = doCallback(msg);
                }
            } catch (Exception e) {
                finish(BellaException.fromException(e));
                e.printStackTrace();
            } finally {
                if(next != null) {
                    next.callback(msg);
                }
            }
        }

        public abstract StreamCompletionResponse doCallback(StreamCompletionResponse msg);

        @Override
        public void onMessageStart(StreamCompletionResponse msg) {
            if(next != null) {
                next.onMessageStart(msg);
            }
        }

        @Override
        public void done() {
            if(next != null) {
                next.done();
            }
        }

        @Override
        public void finish() {
            if(next != null) {
                next.finish();
            }
        }

        @Override
        public void finish(BellaException exception) {
            if(next != null) {
                next.finish(exception);
            }
        }

        public void addLast(StreamCompletionCallback callback) {
            if(next == null) {
                next = callback;
            } else {
                Assert.isTrue(next instanceof StreamCompletionCallbackNode, "callback chain must be StreamCompletionCallbackNode");
                ((StreamCompletionCallbackNode) next).addLast(callback);
            }
        }
    }

    interface ResponsesApiSseCallback extends Callbacks {
        void onEvent(String eventId, String eventType, String eventData);

        void onComplete();

        void onError(BellaException exception);
    }
}
