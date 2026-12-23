package com.sotto.spqr;

import java.security.GeneralSecurityException;
import java.util.Arrays;

/**
 * Signal's post-quantum ratchet (docs/post-quantum-ratchet.md). Every state and key is a secret: the
 * caller stores the states and wipes what it no longer needs. No call changes the state it's given.
 */
public final class Spqr {
    static {
        System.loadLibrary("sotto_spqr");
    }

    /**
     * Whether a session uses the ratchet. {@link #OPEN}: nothing of the other phone's came in yet;
     * there are keys all the same in a session started as {@code known}. So whether a message has
     * keys is told only by {@link Sent#keys} and {@link Received#keys}, never by this.
     */
    public static final int OFF = 0;
    public static final int OPEN = 1;
    public static final int ON = 2;

    /** A message's part of the ratchet. */
    public static final class Sent {
        public final byte[] state;
        /** Go with the message, in this order. */
        public final byte[][] pieces;
        /** One per piece, all to be mixed into the message's key; or none, and nothing is mixed in. */
        public final byte[][] keys;

        Sent(byte[] state, byte[][] pieces, byte[][] keys) {
            this.state = state;
            this.pieces = pieces;
            this.keys = keys;
        }
    }

    /** {@link #state} replaces the old one only once the message itself has opened. */
    public static final class Received {
        public final byte[] state;
        /** As in {@link Sent}. */
        public final byte[][] keys;

        Received(byte[] state, byte[][] keys) {
            this.state = state;
            this.keys = keys;
        }
    }

    private Spqr() {}

    /**
     * A new session's state. The two phones share {@code secret} (32 bytes) and differ in {@code
     * initiator}. {@code known}: the other phone has shown it has the ratchet, by any pieces of its
     * own that came before. Then keys are there from the first message.
     */
    public static byte[] start(boolean initiator, boolean known, byte[] secret) throws GeneralSecurityException {
        return nativeStart(initiator, known, secret);
    }

    /** An empty state is {@link #OFF}. */
    public static int status(byte[] state) throws GeneralSecurityException {
        return nativeStatus(state);
    }

    /** {@code required}: as for {@link #receive}; fails rather than give a message without keys. */
    public static Sent send(byte[] state, boolean required, int pieces) throws GeneralSecurityException {
        byte[][] all = nativeSend(state, required, pieces);
        return new Sent(all[0], Arrays.copyOfRange(all, 1, 1 + pieces), Arrays.copyOfRange(all, 1 + pieces, all.length));
    }

    /**
     * {@code pieces}: a message's, in order. For one of an app without the ratchet: a single empty
     * one. {@code required}: the session began with keys, so every message of it has them; one without
     * is then refused.
     */
    public static Received receive(byte[] state, boolean required, byte[][] pieces) throws GeneralSecurityException {
        byte[][] all = nativeReceive(state, required, pieces);
        return new Received(all[0], Arrays.copyOfRange(all, 1, all.length));
    }

    private static native byte[] nativeStart(boolean initiator, boolean known, byte[] secret) throws GeneralSecurityException;

    private static native int nativeStatus(byte[] state) throws GeneralSecurityException;

    /** The state, the pieces, the keys. */
    private static native byte[][] nativeSend(byte[] state, boolean required, int pieces) throws GeneralSecurityException;

    /** The state, the keys. */
    private static native byte[][] nativeReceive(byte[] state, boolean required, byte[][] pieces) throws GeneralSecurityException;
}
