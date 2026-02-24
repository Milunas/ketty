pluginManagement {
    // Include tla2lincheck plugin build so actors (which uses it) resolves correctly
    includeBuild("../tla2lincheck")
    repositories {
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositories {
        mavenCentral()
    }
}

rootProject.name = "ketty"

// Composite build: resolve com.actors:actors from the sibling actors project
includeBuild("../actors")
