package dev.andre.homecontrol.e2e;

import dev.andre.homecontrol.core.PromptPairing;
import dev.andre.homecontrol.core.PromptPairingResult;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A {@link PromptPairing} double for the browser tests: a TV that counts the prompts it shows and leaves each open
 * until the test answers it.
 */
public class FakePromptPairing implements PromptPairing {

    private final AtomicInteger prompts = new AtomicInteger();
    private volatile CompletableFuture<PromptPairingResult> answer = new CompletableFuture<>();

    /** A TV that has shown no prompt yet. */
    public void reset() {
        prompts.set(0);
        answer = new CompletableFuture<>();
    }

    /** Someone at the TV declines the prompt it shows, and every later one. */
    public void decline(String reason) {
        answer.complete(new PromptPairingResult.Declined(reason));
    }

    public int prompts() {
        return prompts.get();
    }

    @Override
    public String adapterId() {
        return "e2e-prompt";
    }

    @Override
    public String displayName() {
        return "Browser test TV";
    }

    @Override
    public String instructions() {
        return "Accept the request on the browser test TV.";
    }

    @Override
    public PromptPairingResult pair(String host, String name) {
        prompts.incrementAndGet();
        return answer.completeOnTimeout(new PromptPairingResult.Failed("Nobody answered the prompt"),
                10, TimeUnit.SECONDS).join();
    }
}
