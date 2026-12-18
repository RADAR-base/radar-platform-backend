package org.radarbase.delegate

import org.glassfish.grizzly.http.server.HttpServer
import org.glassfish.jersey.grizzly2.httpserver.GrizzlyHttpServerFactory
import org.glassfish.jersey.server.ResourceConfig
import org.radarbase.delegate.config.DelegateConfig
import org.radarbase.jersey.config.ConfigLoader
import java.net.URI

class DelegateApplication {
    companion object {
        @JvmStatic
        fun main(args: Array<String>) {
            val config = ConfigLoader.loadConfig<DelegateConfig>("config.yaml", args)

            val resourceConfig: ResourceConfig =
                ConfigLoader.loadResources(config.resourceConfig, config)

            val server: HttpServer =
                GrizzlyHttpServerFactory
                    .createHttpServer(URI.create(config.baseUri), resourceConfig)

            Runtime.getRuntime().addShutdownHook(
                Thread {
                    server.shutdownNow()
                },
            )

            server.start()
        }
    }
}
