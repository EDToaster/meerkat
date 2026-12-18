package com.tailscale.mclink;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeoutException;

import static org.junit.jupiter.api.Assertions.*;

class HelperFailureTest {
    @Test void findsTheCodedFailureInsideFutureWrappers() {
        HelperFailure original = new HelperFailure(ErrorMessages.INVALID_INVITE, "invalid_invite: illegal base64 data");
        assertSame(original, HelperFailure.of(original));
        assertSame(original, HelperFailure.of(new CompletionException(original)));
        assertSame(original, HelperFailure.of(new ExecutionException(new CompletionException(original))));
    }

    @Test void aTimeoutIsAStartupTimeout() {
        HelperFailure failure = HelperFailure.of(new CompletionException(new TimeoutException()));
        assertEquals(ErrorMessages.STARTUP_TIMEOUT, failure.code());
        assertInstanceOf(CompletionException.class, failure.getCause(), "the original error stays attached for the log");
    }

    @Test void anythingElseIsAGenericHelperFailureThatKeepsItsCause() {
        IOException cause = new IOException("malformed helper event");
        HelperFailure failure = HelperFailure.of(cause);
        assertEquals(ErrorMessages.HELPER_FAILED, failure.code());
        assertSame(cause, failure.getCause());
        assertTrue(failure.getMessage().contains("malformed helper event"), failure.getMessage());
        assertNull(failure.detail());
    }

    @Test void aCauseCycleDoesNotHang() {
        Exception a = new Exception("a");
        Exception b = new Exception("b", a);
        a.initCause(b);
        assertEquals(ErrorMessages.HELPER_FAILED, HelperFailure.of(a).code());
        assertFalse(HelperFailure.isCancellation(a));
    }

    @Test void recognisesACancelledAttempt() {
        CompletableFuture<String> pending = new CompletableFuture<>();
        CompletableFuture<String> dependent = pending.thenApply(String::trim);
        pending.cancel(false);
        Throwable seen = assertThrows(ExecutionException.class, dependent::get);
        assertTrue(HelperFailure.isCancellation(seen));
        assertTrue(HelperFailure.isCancellation(new CancellationException()));
        assertFalse(HelperFailure.isCancellation(new CompletionException(new TimeoutException())));
        assertFalse(HelperFailure.isCancellation(new HelperFailure(ErrorMessages.UNEXPECTED_EXIT, "exit 3")));
    }
}
