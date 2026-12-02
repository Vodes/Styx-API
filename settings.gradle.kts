rootProject.name = "Styx API v2"

val localCommon = file("../Styx-Common")
if (localCommon.isDirectory) {
    includeBuild(localCommon) {
        dependencySubstitution {
            substitute(module("moe.styx:styx-common"))
                .using(project(":styx-common"))
        }
    }
}
