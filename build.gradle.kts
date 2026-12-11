plugins {
    alias(libs.plugins.nexus.publish)
}

nexusPublishing {
    // the sonatype namespace, shared with the kotlin-sdk
    packageGroup.set("dev.openfeature")
    this.repositories {
        sonatype {
            nexusUrl.set(uri("https://ossrh-staging-api.central.sonatype.com/service/local/"))
            snapshotRepositoryUrl.set(uri("https://central.sonatype.com/repository/maven-snapshots/"))
            username = System.getenv("CENTRAL_USERNAME")
            password = System.getenv("CENTRAL_PASSWORD")
        }
    }
}
