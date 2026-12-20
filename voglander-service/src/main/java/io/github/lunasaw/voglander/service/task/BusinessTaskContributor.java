package io.github.lunasaw.voglander.service.task;

/** Bounded admission only. Durable handlers perform actual work, including all media I/O. */
@FunctionalInterface
public interface BusinessTaskContributor {
    void submitDue();
}
