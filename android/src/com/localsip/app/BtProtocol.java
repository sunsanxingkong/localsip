package com.localsip.app;

/** One RFCOMM stream per call. Voice (20 ms PCMU) starts only after ACCEPT/ACK. */
final class BtProtocol {
    static final int CALL=1, ACCEPT=2, ACK=3, AUDIO=4, SAMPLES=160;
    private enum State { WAIT_CALL, WAIT_ACCEPT, RINGING, WAIT_ACK, CONNECTED }
    private State state;
    BtProtocol(boolean outgoing) { state = outgoing ? State.WAIT_ACCEPT : State.WAIT_CALL; }
    synchronized boolean accept() {
        if (state != State.RINGING) return false;
        state = State.WAIT_ACK;
        return true;
    }
    synchronized boolean receive(int signal) {
        if (state == State.WAIT_CALL && signal == CALL) state = State.RINGING;
        else if ((state == State.WAIT_ACCEPT && signal == ACCEPT)
                || (state == State.WAIT_ACK && signal == ACK)) state = State.CONNECTED;
        else return false;
        return true;
    }
}
