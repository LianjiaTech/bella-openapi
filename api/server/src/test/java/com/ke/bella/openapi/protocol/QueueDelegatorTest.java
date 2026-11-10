package com.ke.bella.openapi.protocol;

import com.ke.bella.openapi.EndpointProcessData;
import com.ke.bella.queue.QueueClient;
import com.theokanning.openai.queue.Put;
import org.junit.Before;
import org.junit.Test;
import org.mockito.ArgumentCaptor;

import java.util.Collections;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

public class QueueDelegatorTest {

    private final Map<String, String> request = Collections.singletonMap("model", "test-model");
    private EndpointProcessData processData;
    private QueueClient queueClient;
    private QueueDelegator delegator;

    @Before
    public void setUp() {
        processData = new EndpointProcessData();
        processData.setRequestId("request-1205");
        processData.setBellaTraceId("bella-trace-1205");
        processData.setEndpoint("/v1/chat/completions");
        processData.setMaxWaitSec(60);
        processData.setQueueName("test-queue");
        processData.setApikey("test-apikey");
        queueClient = mock(QueueClient.class);
        delegator = new QueueDelegator(queueClient, processData);
    }

    @Test
    public void buildPutUsesRequestIdAsTraceIdAndPreservesFields() {
        assertPut(delegator.buildPut(request), "test-queue");
    }

    @Test
    public void buildPutWithoutQueueNamePreservesTraceIdAndFields() {
        processData.setQueueName(null);

        assertPut(delegator.buildPut(request), null);
    }

    @Test
    public void buildPutWithBlankQueueNameLeavesQueueUnset() {
        processData.setQueueName("   ");

        assertPut(delegator.buildPut(request), null);
    }

    @Test
    public void buildPutWithoutRequestIdDoesNotUseBellaTraceId() {
        processData.setRequestId(null);

        Put put = delegator.buildPut(request);

        assertNull(put.getTraceId());
        assertPut(put, "test-queue");
    }

    @Test
    public void httpDelegatorPassesRequestIdToBlockingPut() {
        delegator.httpDelegator().request(request, String.class, null);

        ArgumentCaptor<Put> putCaptor = ArgumentCaptor.forClass(Put.class);
        verify(queueClient).blockingPut(putCaptor.capture(), eq("test-apikey"), eq(String.class), isNull());
        assertPut(putCaptor.getValue(), "test-queue");
    }

    @Test
    public void streamDelegatorPassesRequestIdToStreamingPut() {
        BellaEventSourceListener listener = mock(BellaEventSourceListener.class);

        delegator.streamDelegator().request(request, listener);

        ArgumentCaptor<Put> putCaptor = ArgumentCaptor.forClass(Put.class);
        verify(queueClient).streamingPut(putCaptor.capture(), eq("test-apikey"), eq(listener));
        assertPut(putCaptor.getValue(), "test-queue");
    }

    private void assertPut(Put put, String expectedQueue) {
        assertEquals(processData.getRequestId(), put.getTraceId());
        assertEquals(request, put.getData());
        assertEquals("/v1/chat/completions", put.getEndpoint());
        assertEquals(Integer.valueOf(60), put.getTimeout());
        assertEquals(expectedQueue, put.getQueue());
    }
}
