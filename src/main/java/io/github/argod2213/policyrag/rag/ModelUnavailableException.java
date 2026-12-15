package io.github.argod2213.policyrag.rag;

/** The chat model could not be reached or failed (timeout, provider outage, quota). Mapped to 503. */
public class ModelUnavailableException extends RuntimeException {

    public ModelUnavailableException(Throwable cause) {
        super("The language model is temporarily unavailable. Please try again shortly.", cause);
    }
}
