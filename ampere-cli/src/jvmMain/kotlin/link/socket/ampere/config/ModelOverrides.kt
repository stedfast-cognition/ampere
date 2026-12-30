package link.socket.ampere.config

import link.socket.ampere.agents.domain.routing.capability.ModelDescriptorSource
import link.socket.ampere.agents.domain.routing.capability.YamlModelDescriptorSource

/**
 * The model catalogue every `AgentFactory` the CLI builds from [config] routes over: the
 * bundled one, with the `model-overrides:` section of the file [config] was read from layered
 * on top (AMPR-558). Null, which leaves a factory on the bundled catalogue, when there is no
 * configuration file.
 */
fun modelDescriptorSource(config: AmpereConfig?): ModelDescriptorSource? =
    config?.sourceFile?.let { file -> YamlModelDescriptorSource(file) }
