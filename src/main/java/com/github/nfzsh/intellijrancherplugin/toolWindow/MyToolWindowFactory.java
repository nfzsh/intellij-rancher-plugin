package com.github.nfzsh.intellijrancherplugin.toolWindow;

import com.intellij.openapi.project.Project;
import com.intellij.openapi.wm.ToolWindow;
import com.intellij.openapi.wm.ToolWindowFactory;
import com.intellij.ui.content.Content;
import com.intellij.ui.content.ContentFactory;
import org.jetbrains.annotations.NotNull;

/**
 * Rancher 工具窗口工厂。
 *
 * <p>使用 Java 实现而不是 Kotlin：2023.3 的 ToolWindowFactory 是旧式 Kotlin 接口，
 * Kotlin 编译器会为所有默认方法生成桥接覆写（包括被标记为 Internal 的
 * getAnchor/getIcon/manage），从而触发 Plugins Verifier 的 INTERNAL_API_USAGES。
 * javac 只生成实际需要的方法，不产生这些合成覆写。</p>
 */
public final class MyToolWindowFactory implements ToolWindowFactory {

    @Override
    @SuppressWarnings("removal")
    public void createToolWindowContent(@NotNull Project project, @NotNull ToolWindow toolWindow) {
        ToolWindowPanel panel = new ToolWindowPanel(project);
        Content content = ContentFactory.getInstance().createContent(panel, null, false);
        toolWindow.getContentManager().addContent(content);
    }

    @Override
    public boolean shouldBeAvailable(@NotNull Project project) {
        return true;
    }
}
