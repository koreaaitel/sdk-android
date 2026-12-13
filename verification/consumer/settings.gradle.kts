pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        exclusiveContent {
            forRepository { maven { url = uri("vendor/koreaaitel-maven") } }
            filter { includeGroup("com.koreaaitel") }
        }
        google()
        mavenCentral()
    }
}
rootProject.name = "VoiceConsumer"
