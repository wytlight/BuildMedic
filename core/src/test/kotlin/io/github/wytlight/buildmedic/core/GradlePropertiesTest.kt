package io.github.wytlight.buildmedic.core

import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals

class GradlePropertiesTest {
    private val user = Files.createTempDirectory("gradle-user-home")
    private val project = Files.createTempDirectory("project")

    @Test fun `user-level file wins when it sets the key`() {
        Files.writeString(user.resolve("gradle.properties"), "org.gradle.jvmargs=-Xmx8g\nsecret=hunter2\n")
        Files.writeString(project.resolve("gradle.properties"), "org.gradle.jvmargs=-Xmx2g\n")
        assertEquals(user.resolve("gradle.properties"), GradleProperties.fileFor("org.gradle.jvmargs", project, user))
    }

    @Test fun `project file when only it sets the key`() {
        Files.writeString(user.resolve("gradle.properties"), "secret=hunter2\n")
        Files.writeString(project.resolve("gradle.properties"), "kotlin.daemon.jvmargs=-Xmx2g\n")
        assertEquals(project.resolve("gradle.properties"), GradleProperties.fileFor("kotlin.daemon.jvmargs", project, user))
    }

    @Test fun `project file when nobody sets it, even if it doesn't exist yet`() =
        assertEquals(project.resolve("gradle.properties"), GradleProperties.fileFor("kotlin.daemon.jvmargs", project, user))
}
