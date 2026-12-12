package ars.rockycube.messaging

import com.google.gson.Gson
import ars.rockycube.stomp.HttpHeaders
import ars.rockycube.stomp.StompClient
import ars.rockycube.stomp.StompHeaders
import ars.rockycube.stomp.frame.Frame
import ars.rockycube.stomp.listener.ConnectedListener
import ars.rockycube.stomp.listener.ErrorListener
import ars.rockycube.stomp.listener.ReceiptListener
import ars.rockycube.stomp.listener.WebSocketCloseListener
import org.moqui.context.ExecutionContext
import org.slf4j.Logger
import org.slf4j.LoggerFactory

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/*
    Tool to relay messages to JMS (STOMP over WebSocket).

    publish() / publishAll() are the way to send: a connection is opened for the call, every message is sent with a receipt and the call returns only when the
    broker has CONFIRMED it, or says why not (a full queue, a refused login, no answer in time). The connection is closed at the end, so a broker that
    was not there at the start of Moqui, or that closed a connection after a refusal, costs nothing: the next call opens a new one. A message is "sent"
    only when it has a receipt: the caller (the outbox of the partner directory) keeps it until then.

    getStompClient() is the older, long-lived connection (one way, no confirmation, never reconnects); it is opened on first use only.
 */

class MessageRelayTool {
    protected final static Logger logger = LoggerFactory.getLogger(MessageRelayTool.class)
    protected ExecutionContext ec
    protected Gson gson

    protected final String uri
    protected final HttpHeaders httpHeaders
    private StompClient stompClient

    MessageRelayTool(ExecutionContext ec, String uri, HttpHeaders httpHeaders) {
        this.ec = ec
        this.uri = uri
        this.httpHeaders = httpHeaders
        this.gson = new Gson()
        logger.info("MessageRelayTool ready for '${uri}', it connects when it publishes")
    }

    /** The outcome of one message of publishAll: sent = the broker confirmed it; otherwise error says why (it was not sent, or not confirmed). */
    static class Result {
        boolean sent
        String error
        Map toMap() { return [sent: sent, error: error] }
    }

    /**
     * Publishes one message and waits for the broker's confirmation. Throws IllegalStateException with the reason when the broker did not confirm it.
     * @param destination  e.g. /queue/directory.sync.sharepoint or /topic/directory.events.partner
     * @param headers      message headers (strings), e.g. canonicalId, originSystem, correlationId
     * @param timeoutMs    how long to wait for the connection and for each receipt
     */
    void publish(String destination, Map<String, String> headers, String body, long timeoutMs = 10000L) {
        Result r = publishAll([[destination: destination, headers: headers, body: body]], timeoutMs).get(0)
        if (!r.sent) throw new IllegalStateException(r.error ?: "The broker did not confirm the message")
    }

    /**
     * Publishes the messages in order over ONE connection, each one waiting for its receipt. The first refusal or timeout ends the batch (the broker closes
     * the connection after a refusal): that message and every later one come back as not sent, so the caller leaves them pending and retries later.
     * @param messages  [[destination:, headers: [:], body:], ...]
     * @return one Result per message, in order
     */
    List<Result> publishAll(List<Map> messages, long timeoutMs = 10000L) {
        List<Result> results = messages.collect { new Result(sent: false, error: "Not sent: an earlier message of the batch was refused") }
        if (!messages) return results

        final Exchange x = new Exchange()
        StompClient client = null
        try {
            client = StompClient.clientOverWebsocket(uri, httpHeaders)
            client.setErrorListener({ Frame f -> x.fail(f.headers?.getHeader("message") ?: (f.body ? f.body.toString().take(200) : "the broker sent an ERROR frame")) } as ErrorListener)
            client.setGlobalReceiptListener({ Frame f -> x.receipt(f.headers?.getReceiptId()) } as ReceiptListener)
            client.setWebSocketCloseListener({ int code, String reason, boolean remote ->
                x.fail("the connection to the broker was closed (${code}${reason ? ' ' + reason : ''})".toString())
            } as WebSocketCloseListener)
            client.connect({ StompHeaders h -> x.connected.countDown() } as ConnectedListener)

            if (!x.connected.await(timeoutMs, TimeUnit.MILLISECONDS) || x.failure != null || !client.isConnected()) {
                String why = x.failure ?: "no answer from the broker in ${timeoutMs} ms"
                results.each { it.error = "Not connected: " + why }
                return results
            }

            String batch = Long.toString(System.nanoTime(), 36)
            for (int i = 0; i < messages.size(); i++) {
                Map m = messages[i]
                String receipt = "rcpt-${batch}-${i}".toString()
                StompHeaders h = new StompHeaders()
                m.headers?.each { k, v -> if (v != null) h.addHeader(k.toString(), v.toString()) }
                h.addHeader("persistent", "true")
                h.addHeader("receipt", receipt)
                x.expect(receipt)
                client.send(m.destination as String, h, m.body as String)
                if (!x.answered.await(timeoutMs, TimeUnit.MILLISECONDS)) {
                    results[i].error = "The broker did not confirm the message in ${timeoutMs} ms"
                    break
                }
                if (x.failure != null) {
                    results[i].error = "The broker refused the message: " + x.failure
                    break
                }
                results[i].sent = true
                results[i].error = null
            }
        } catch (Throwable t) {
            logger.warn("Publishing to JMS failed: ${t.class.simpleName}: ${t.message}")
            results.findAll { !it.sent }.each { it.error = "Publishing failed: ${t.class.simpleName}: ${t.message}".toString() }
        } finally {
            try { client?.disconnect(null) } catch (Throwable ignored) { }
        }
        return results
    }

    /** What the listeners of one batch share with the sending loop: the connection, the receipt being waited for, the first failure. */
    private static class Exchange {
        final CountDownLatch connected = new CountDownLatch(1)
        volatile CountDownLatch answered = new CountDownLatch(1)
        volatile String waitingFor
        volatile String failure

        void expect(String receiptId) { waitingFor = receiptId; answered = new CountDownLatch(1) }
        void receipt(String receiptId) { if (receiptId != null && receiptId == waitingFor) answered.countDown() }
        // the text of a STOMP header has \c for a colon; the broker's reason can run on with the message it refused, so it is cut
        void fail(String why) {
            String text = (why ?: "").replace("\\c", ":").replace("\\n", " ")
            // Artemis answers a refused send with the whole message it refused (no reason): AMQ339011 is the address being full (policy FAIL)
            def m = (text =~ /^(AMQ\d+) (Error sending message).*?address=([^,\]]+)/)
            if (m.find()) text = "${m.group(1)} ${m.group(2)} to ${m.group(3)} (the broker refused it; the address is probably full)".toString()
            if (failure == null) failure = text.take(200)
            connected.countDown(); answered.countDown()
        }
    }

    /** Closes the long-lived connection if it was ever opened (Moqui shutdown). */
    synchronized void close() {
        if (stompClient != null) try { stompClient.disconnect(null) } catch (Throwable t) { logger.error('Error while closing the JMS connection', t) }
    }

    /** The long-lived connection of the first version: one way, no confirmation, no reconnect. Use publish() instead. */
    synchronized StompClient getStompClient() {
        if (stompClient == null) {
            this.stompClient = StompClient.clientOverWebsocket(uri, httpHeaders)
            this.stompClient = stompClient.connect(new ConnectedListener() {
                @Override
                public void onConnected(StompHeaders stompHeaders) {
                    logger.info("Communication to JMS server established")
                }
            })
        }
        return stompClient
    }
}
