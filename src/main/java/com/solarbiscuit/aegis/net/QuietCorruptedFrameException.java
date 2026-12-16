package com.solarbiscuit.aegis.net;

import io.netty.handler.codec.CorruptedFrameException;

/**
 * A {@link CorruptedFrameException} without a stack trace, for frames a hostile client sends on purpose: the message says
 * everything, and a flood of them should not cost a stack walk each. Keeps the Netty type, so handlers that check for it
 * still match.
 */
public class QuietCorruptedFrameException extends CorruptedFrameException {
    public QuietCorruptedFrameException(String message) {
        super(message);
    }

    @Override
    public synchronized Throwable fillInStackTrace() {
        return this;
    }
}
