package com.github.nfzsh.intellijrancherplugin.toolWindow;

import com.intellij.openapi.project.Project;
import com.intellij.openapi.wm.ToolWindow;
import com.intellij.openapi.wm.ToolWindowFactory;
import org.jetbrains.annotations.NotNull;

/**
 * 日志工具窗口占位工厂。
 *
 * <p>与 {@link MyToolWindowFactory} 一样使用 Java 实现，避免 Kotlin 编译器为
 * ToolWindowFactory 的默认方法生成桥接覆写，从而触发 INTERNAL_API_USAGES。</p>
 */
public final class LogWindowFactory implements ToolWindowFactory {

    @Override
    public void createToolWindowContent(@NotNull Project project, @NotNull ToolWindow toolWindow) {
    }
}
