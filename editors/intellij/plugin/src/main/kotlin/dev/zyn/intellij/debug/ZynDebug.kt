package dev.zyn.intellij.debug

import com.intellij.execution.ExecutionResult
import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.execution.configurations.RunProfile
import com.intellij.execution.executors.DefaultDebugExecutor
import com.intellij.execution.runners.ExecutionEnvironment
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.platform.dap.DapBreakpointsDescription
import com.intellij.platform.dap.DapLaunchArgumentsProvider
import com.intellij.platform.dap.DapStartRequest
import com.intellij.platform.dap.DebugAdapterDescriptor
import com.intellij.platform.dap.DebugAdapterId
import com.intellij.platform.dap.DebugAdapterSupportProvider
import com.intellij.platform.dap.LaunchRequestArguments
import com.intellij.platform.dap.connection.CommandLineDebugAdapterHandle
import com.intellij.platform.dap.connection.DebugAdapterHandle
import com.intellij.platform.dap.xdebugger.DapFunctionBreakpointType
import com.intellij.platform.dap.xdebugger.DapLineBreakpointTypeBase
import com.intellij.platform.dap.xdebugger.DefaultDapEditorsProvider
import com.intellij.util.execution.ParametersListUtil
import com.intellij.xdebugger.breakpoints.XBreakpoint
import com.intellij.xdebugger.breakpoints.XBreakpointProperties
import com.intellij.xdebugger.breakpoints.XBreakpointType
import dev.zyn.intellij.ZynRunConfiguration
import dev.zyn.intellij.ZynRunOptions
import dev.zyn.intellij.isZyn
import dev.zyn.intellij.zynCommand
import dev.zyn.intellij.zynWorkingDirectory

/*
 * Debugging through IntelliJ's own Debug Adapter Protocol client (IntelliJ 2026.3 and newer): Debug on a Zyn run
 * configuration that runs a program or its tests starts `zyn dap`, which runs it with the breakpoints set in the
 * editor. Everything else (stepping, the frames and their variables, evaluating, the threads) is IntelliJ's.
 *
 * This is an optional part of the plugin (dev.zyn.intellij.debug.xml): in IntelliJ versions without the DAP client,
 * it isn't loaded, and the rest of the plugin works as before.
 */

object ZynDebugAdapter : DebugAdapterId("zyn", "Zyn")

class ZynDebugAdapterSupportProvider : DebugAdapterSupportProvider<ZynDebugAdapter> {
    override val adapterId = ZynDebugAdapter

    override fun createDebugAdapterDescriptor(project: Project) = ZynDebugAdapterDescriptor()
}

class ZynDebugAdapterDescriptor : DebugAdapterDescriptor<ZynDebugAdapter>() {
    override val id = ZynDebugAdapter

    override val breakpointsDescription = DapBreakpointsDescription(
        sourceBreakpointType = ZynLineBreakpointType::class.java,
        exceptionBreakpointType = ZynErrorBreakpointType::class.java,
        functionBreakpointType = ZynFunctionBreakpointType::class.java,
    )

    override suspend fun launchDebugAdapter(environment: ExecutionEnvironment, executionResult: ExecutionResult?, sessionId: String): DebugAdapterHandle {
        val command = GeneralCommandLine(zynCommand(), "dap").withCharset(Charsets.UTF_8)
        val configuration = environment.runProfile as? ZynRunConfiguration
        // zyn dap runs the program in its own folder, so it starts in the run configuration's
        zynWorkingDirectory(environment.project, configuration?.options)?.let { command.withWorkDirectory(it) }
        return CommandLineDebugAdapterHandle(command)
    }
}

/** Debug is offered for the run configurations that run a program or its tests. */
class ZynLaunchArgumentsProvider : DapLaunchArgumentsProvider {
    override fun isApplicable(executorId: String, profile: RunProfile): Boolean =
        executorId == DefaultDebugExecutor.EXECUTOR_ID && profile is ZynRunConfiguration && debuggable(profile.options)

    override fun getLaunchArguments(project: Project, profile: RunProfile): LaunchRequestArguments =
        LaunchRequestArguments(ZynDebugAdapter, DapStartRequest.Launch, launchArguments(project, (profile as ZynRunConfiguration).options))
}

/** The commands Debug works with. */
fun debuggable(o: ZynRunOptions): Boolean = commandOf(o) == "run" || commandOf(o) == "test"

private fun commandOf(o: ZynRunOptions): String {
    val command = o.command.orEmpty().trim().ifEmpty { "run" }
    // Older configurations ran a test with command run and a test name
    return if (command == "run" && o.test.orEmpty().isNotEmpty()) "test" else command
}

/** zyn dap's launch arguments for a run configuration: the same as a VS Code launch.json configuration's. */
fun launchArguments(project: Project, o: ZynRunOptions): Map<String, Any> {
    val folder = zynWorkingDirectory(project, o)
    val args = mutableMapOf<String, Any>(
        // A project's folder runs its main file
        "program" to o.file.orEmpty().ifBlank { folder ?: "." },
        "args" to ParametersListUtil.parse(o.programArguments.orEmpty()),
    )
    val test = o.test.orEmpty()
    if (commandOf(o) == "test") {
        args["test"] = true
        if (test.isNotEmpty() && test != "*") args["testName"] = test
    }
    if ("--jvm" in ParametersListUtil.parse(o.commandArguments.orEmpty())) args["jvm"] = true
    return args
}

/** Breakpoints on the lines of .zyn files. */
class ZynLineBreakpointType : DapLineBreakpointTypeBase("zyn-line", "Zyn Line Breakpoints", DefaultDapEditorsProvider()) {
    override fun canPutAt(file: VirtualFile, line: Int, project: Project): Boolean = isZyn(file)
}

/** Breakpoints that stop when a function is called: `square`, or a method's, `area` or `Box.area`. */
class ZynFunctionBreakpointType : DapFunctionBreakpointType("zyn-function", "Zyn Function Breakpoints")

/**
 * Stopping when an error is about to end the program: zyn dap does it by default (its "uncaught" filter), so this type
 * has no breakpoints of its own to add. It's there because IntelliJ's DAP client wants one.
 */
class ZynErrorBreakpointType : XBreakpointType<XBreakpoint<ZynErrorBreakpointProperties>, ZynErrorBreakpointProperties>("zyn-error", "Zyn Error Breakpoints") {
    override fun getDisplayText(breakpoint: XBreakpoint<ZynErrorBreakpointProperties>) = "An error that ends the program"
    override fun createProperties() = ZynErrorBreakpointProperties()
    override fun isAddBreakpointButtonVisible() = false
}

class ZynErrorBreakpointProperties : XBreakpointProperties<ZynErrorBreakpointProperties>() {
    override fun getState() = this
    override fun loadState(state: ZynErrorBreakpointProperties) {}
}
