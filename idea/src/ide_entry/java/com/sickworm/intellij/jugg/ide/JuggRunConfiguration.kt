package com.sickworm.intellij.jugg.ide

import com.intellij.execution.*
import com.intellij.execution.configurations.*
import com.intellij.execution.runners.ExecutionEnvironment
import com.intellij.execution.runners.ProgramRunner
import com.intellij.openapi.components.BaseState
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.options.SettingsEditor
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Key
import com.intellij.openapi.util.NotNullLazyValue
import com.intellij.ui.IconManager
import com.sickworm.intellij.jugg.deploy.run.AsDeployerCompat
import com.sickworm.intellij.jugg.loader.JuggInitializer
import javax.swing.JComponent

/**
 * Implementation of [RunConfigurationBase], which is for managing config content.
 */
class JuggRunConfiguration(
    project: Project,
    factory: ConfigurationFactory,
    name: String,
) : RunConfigurationBase<JuggRunConfigurationOptions>(project, factory, name) {

    override fun getType(): ConfigurationType {
        return JuggConfigurationType.getInstance()
    }

    override fun getConfigurationEditor(): SettingsEditor<out RunConfiguration> {
        return JuggSettingsEditor()
    }

    override fun getState(executor: Executor, environment: ExecutionEnvironment): RunProfileState {
        return JuggRunProfileState(project, state!!, runProfile = this, stateExecutor = executor)
    }

    override fun onNewConfigurationCreated() {
        super.onNewConfigurationCreated()
        state?.cliRunConfigurationId = null
    }

    override fun onConfigurationCopied() {
        super.onConfigurationCopied()
        state?.cliRunConfigurationId = null
    }

    override fun <T : Any?> getUserData(key: Key<T>): T? {
        ensureSetAllowSelectDevice() // JuggRunConfiguration creation will invoke here first
        return super.getUserData(key)
    }

    private val allowSelectDeviceInitializedKey = Key.create<Boolean>("jugg.allowSelectDeviceInitialized")

    private fun ensureSetAllowSelectDevice() {
        try {
            if (super.getUserData(allowSelectDeviceInitializedKey) == true) return
            AsDeployerCompat.setAllowSelectDevice(this)
            super.putUserData(allowSelectDeviceInitializedKey, true)
        } catch (e: Throwable) {
            // error in panda for get()
            // java.lang.NoSuchMethodError: 'java.lang.Object com.sickworm.intellij.jugg.ide.JuggRunConfiguration.get()'
            Logger.getInstance("JuggRunConfiguration").warn("ensureSetAllowSelectDevice", e)
        }
    }
}

/**
 * Implementation of [ConfigurationTypeBase], which is for creating a run configuration.
 */
class JuggConfigurationType : ConfigurationTypeBase(
    this::class.toString(),
    "Jugg",
    "Run Jugg compilation",
    NotNullLazyValue.createValue { IconManager.getInstance().getIcon("res/icons/run_configuration.svg", JuggConfigurationType::class.java) },
) {
    init {
        addFactory(object : ConfigurationFactory(this) {
            override fun createTemplateConfiguration(project: Project): RunConfiguration {
                return JuggRunConfiguration(project, this, "run Jugg")
            }

            override fun getOptionsClass(): Class<out BaseState> {
                return JuggRunConfigurationOptions::class.java
            }

            override fun getId(): String {
                return "Jugg"
            }

            override fun isEditableInDumbMode(): Boolean {
                return true
            }
        })
    }

    @Suppress("CompanionObjectInExtension")
    companion object {
        @JvmStatic
        fun getInstance(): JuggConfigurationType {
            return ConfigurationTypeUtil.findConfigurationType(JuggConfigurationType::class.java)
        }
    }
}

/**
 * Implementation of [RunConfigurationOptions], which is for handing config load/save.
 */
class JuggSettingsEditor : SettingsEditor<JuggRunConfiguration>() {

    override fun resetEditorFrom(s: JuggRunConfiguration) {
        val state = s.state ?: return
        val component = component as JuggRunSettingsComponentWrapper
        if (component.impl == null) {
            val impl = JuggInitializer.getManager(s.project)?.getJuggRunSettingsComponent() ?: return
            component.setImpl(impl)
        }
        component.impl?.updateUi(state, s.name)
        component.impl?.initUpload(s.project)
    }

    override fun applyEditorTo(s: JuggRunConfiguration) {
        val component = component as JuggRunSettingsComponentWrapper
        component.impl?.updateJuggRunConfigurationOptions(s.state)
    }

    override fun createEditor(): JComponent {
        return JuggRunSettingsComponentWrapper()
    }

}

/**
 * Implementation of [RunConfigurationOptions], which is for executing run configuration.
 */
class JuggRunProfileState(
    private val project: Project,
    private val options: JuggRunConfigurationOptions,
    private val runProfile: RunProfile? = null,
    private val stateExecutor: Executor? = null,
) : RunProfileState {

    override fun execute(executor: Executor?, runner: ProgramRunner<*>): ExecutionResult {
        val juggManager = JuggInitializer.getManager(project) ?: return DefaultExecutionResult()
        val actualExecutor = executor ?: stateExecutor
        return juggManager.runTask(options, actualExecutor, runProfile, null)
    }
}
