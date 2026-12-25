package net.momirealms.craftengine.core.pack.workflow;
public record PackWorkflowType<T extends PackWorkflow>(net.momirealms.craftengine.core.util.Key id, PackWorkflowFactory<T> factory) { }
