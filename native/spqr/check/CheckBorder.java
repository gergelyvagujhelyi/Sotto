import com.sotto.spqr.Spqr;
import java.security.GeneralSecurityException;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicReference;

/** The ratchet through its JNI border, on a computer's Java (check.sh). */
public final class CheckBorder {
    interface Call { Object run() throws Exception; }

    static void check(boolean ok, String what) {
        if (!ok) throw new AssertionError(what);
    }

    static void refused(String what, Class<?> as, Call call) throws Exception {
        try {
            call.run();
        } catch (Exception e) {
            check(as.isInstance(e), what + ": " + e);
            return;
        }
        throw new AssertionError(what + " went through");
    }

    static void chat() throws Exception {
        byte[] secret = new byte[32];
        Arrays.fill(secret, (byte) 7);
        byte[][] st = {Spqr.start(true, false, secret), Spqr.start(false, false, secret)};
        check(Spqr.status(st[0]) == Spqr.OPEN, "open at first");
        for (int i = 0; i < 2000; i++) {
            int who = i % 3 == 0 ? 0 : 1;
            byte[] before = st[who].clone();
            Spqr.Sent s = Spqr.send(st[who], false, 8);
            check(Arrays.equals(before, st[who]), "the state given stays as it was");
            Spqr.Received r = Spqr.receive(st[1 - who], false, s.pieces);
            check(s.pieces.length == 8 && s.keys.length == (i == 0 ? 0 : 8), "keys from the answer on: " + i);
            check(Arrays.deepEquals(s.keys, r.keys), "the same keys: " + i);
            st[who] = s.state;
            st[1 - who] = r.state;
        }
        check(Spqr.status(st[0]) == Spqr.ON && Spqr.status(st[1]) == Spqr.ON, "on");
    }

    public static void main(String[] args) throws Exception {
        chat();
        byte[] secret = new byte[32];
        byte[] state = Spqr.start(true, true, secret);
        Class<?> security = GeneralSecurityException.class;
        refused("a short secret", security, () -> Spqr.start(true, true, new byte[31]));
        refused("a broken state", security, () -> Spqr.send(new byte[] {-1, -1, -1}, true, 8));
        refused("no pieces", security, () -> Spqr.receive(state, true, new byte[0][]));
        refused("too many pieces", security, () -> Spqr.receive(state, true, new byte[100_000][0]));
        refused("a negative count", security, () -> Spqr.send(state, true, -1));
        refused("a message without the ratchet where it's required", security, () -> Spqr.receive(state, true, new byte[][] {{}}));
        refused("a null state", Exception.class, () -> Spqr.send(null, true, 8));
        refused("a null piece", Exception.class, () -> Spqr.receive(state, true, new byte[][] {null}));
        check(Spqr.status(state) == Spqr.OPEN && Spqr.send(state, true, 8).keys.length == 8, "keys at once in a session started as known");
        Spqr.Sent keyless = Spqr.send(Spqr.start(false, false, secret), false, 8);
        refused("pieces without keys where they're required", security, () -> Spqr.receive(state, true, keyless.pieces));
        byte[] off = Spqr.receive(Spqr.start(true, false, secret), false, new byte[][] {{}}).state;
        check(Spqr.status(off) == Spqr.OFF && Spqr.send(off, false, 8).keys.length == 0, "off with an older app");

        refused("sending without keys where they're required", security, () -> Spqr.send(new byte[0], true, 8));

        AtomicReference<Throwable> failed = new AtomicReference<>();
        Thread[] threads = new Thread[8];
        for (int i = 0; i < threads.length; i++) {
            threads[i] = new Thread(() -> {
                try { chat(); } catch (Throwable t) { failed.set(t); }
            });
            threads[i].start();
        }
        for (Thread t : threads) t.join();
        if (failed.get() != null) throw new AssertionError("on several threads", failed.get());
        System.out.println("The JNI border holds");
    }
}
