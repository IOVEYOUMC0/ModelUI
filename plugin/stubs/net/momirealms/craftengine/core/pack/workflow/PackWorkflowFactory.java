package net.momirealms.craftengine.core.pack.workflow;
@FunctionalInterface
public interface PackWorkflowFactory<T extends PackWorkflow> {
    T create(net.momirealms.craftengine.core.plugin.config.ConfigSection section);
}
