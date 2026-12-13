/*
 * Copyright 2014-2021 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.server.metrics.micrometer

import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.application.hooks.*
import io.ktor.server.request.*
import io.ktor.server.routing.*
import io.ktor.util.*
import io.ktor.utils.io.*
import io.micrometer.core.instrument.Meter
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.Tag.of
import io.micrometer.core.instrument.Timer
import io.micrometer.core.instrument.binder.MeterBinder
import io.micrometer.core.instrument.binder.jvm.ClassLoaderMetrics
import io.micrometer.core.instrument.binder.jvm.JvmGcMetrics
import io.micrometer.core.instrument.binder.jvm.JvmMemoryMetrics
import io.micrometer.core.instrument.binder.jvm.JvmThreadMetrics
import io.micrometer.core.instrument.binder.system.FileDescriptorMetrics
import io.micrometer.core.instrument.binder.system.ProcessorMetrics
import io.micrometer.core.instrument.binder.system.UptimeMetrics
import io.micrometer.core.instrument.config.MeterFilter
import io.micrometer.core.instrument.distribution.DistributionStatisticConfig
import io.micrometer.core.instrument.logging.LoggingMeterRegistry
import java.util.concurrent.atomic.AtomicInteger

/**
 * A configuration for the [MicrometerMetrics] plugin.
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.metrics.micrometer.MicrometerMetricsConfig)
 */
@KtorDsl
public class MicrometerMetricsConfig {
    /**
     * Specifies the base name (prefix) of Ktor metrics used for monitoring HTTP requests.
     * For example, the default "ktor.http.server.requests" values results in the following metrics:
     * - "ktor.http.server.requests.active"
     * - "ktor.http.server.requests.seconds.max"
     *
     * If you change it to "custom.metric.name", the mentioned metrics will look as follows:
     * - "custom.metric.name.active"
     * - "custom.metric.name.seconds.max"
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.metrics.micrometer.MicrometerMetricsConfig.metricName)
     *
     * @see [MicrometerMetrics]
     */
    public var metricName: String = "ktor.http.server.requests"

    /**
     * Specifies the meter registry for your monitoring system.
     * The example below shows how to create the `PrometheusMeterRegistry`:
     * ```kotlin
     * install(MicrometerMetrics) {
     *     registry = PrometheusMeterRegistry(PrometheusConfig.DEFAULT)
     * }
     * ```
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.metrics.micrometer.MicrometerMetricsConfig.registry)
     *
     * @see [MicrometerMetrics]
     */
    public var registry: MeterRegistry = LoggingMeterRegistry()
        set(value) {
            field.close()
            field = value
        }

    /**
     * Specifies if requests for non-existent routes should
     * contain a request path or fallback to common `n/a` value. `false` by default.
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.metrics.micrometer.MicrometerMetricsConfig.distinctNotRegisteredRoutes)
     *
     * @see [MicrometerMetrics]
     */
    public var distinctNotRegisteredRoutes: Boolean = false

    /**
     * Allows you to configure a set of metrics for monitoring the JVM.
     * To disable these metrics, assign an empty list to [meterBinders]:
     * ```kotlin
     * meterBinders = emptyList()
     * ```
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.metrics.micrometer.MicrometerMetricsConfig.meterBinders)
     *
     * @see [MicrometerMetrics]
     */
    public var meterBinders: List<MeterBinder>
        get() = _meterBinders ?: defaultMeterBinders
        set(value) {
            _meterBinders = value
        }

    private var _meterBinders: List<MeterBinder>? = null
    private val defaultMeterBinders: List<MeterBinder> by lazy {
        if (isManagementFactoryAvailable) {
            listOf(
                ClassLoaderMetrics(),
                JvmMemoryMetrics(),
                JvmGcMetrics(),
                ProcessorMetrics(),
                JvmThreadMetrics(),
                FileDescriptorMetrics(),
                UptimeMetrics(),
            )
        } else {
            emptyList()
        }
    }

    /**
     * Configures the histogram and/or percentiles for all request timers.
     * By default, 50%, 90% , 95% and 99% percentiles are configured.
     * If your backend supports server side histograms, you should enable these instead
     * with [DistributionStatisticConfig.Builder.percentilesHistogram] as client side percentiles cannot be aggregated.
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.metrics.micrometer.MicrometerMetricsConfig.distributionStatisticConfig)
     *
     * @see [MicrometerMetrics]
     */
    public var distributionStatisticConfig: DistributionStatisticConfig =
        DistributionStatisticConfig.Builder().percentiles(0.5, 0.9, 0.95, 0.99).build()

    /**
     * Controls whether the plugin registers a [MeterFilter] that applies [distributionStatisticConfig]
     * to its request timers.
     *
     * Set to `false` if you register meters with [registry] before installing this plugin: Micrometer
     * emits a warning when a [MeterFilter] is configured after a [Meter] has already been registered.
     * When disabled, configure distribution statistics on the [registry] yourself before installing
     * the plugin, otherwise [distributionStatisticConfig] has no effect.
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.metrics.micrometer.MicrometerMetricsConfig.registerDistributionStatisticConfig)
     *
     * @see [MicrometerMetrics]
     */
    public var registerDistributionStatisticConfig: Boolean = true

    /**
     * Specifies the HTTP request methods for which metrics are collected.
     *
     * By default, metrics are collected only for [HttpMethod.DefaultMethods].
     * Add non-default methods, such as [HttpMethod.Query], to collect metrics
     * for routes that use them.
     * Setting this property replaces the default set of monitored methods.
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.metrics.micrometer.MicrometerMetricsConfig.monitoredHttpMethods)
     *
     * @see [MicrometerMetrics]
     */
    public var monitoredHttpMethods: Set<HttpMethod> = HttpMethod.DefaultMethods.toSet()

    internal var timerBuilder: Timer.Builder.(ApplicationCall, Throwable?) -> Unit = { _, _ -> }
    internal val filters = mutableListOf<(ApplicationCall) -> Boolean>()

    /**
     * Configures micrometer timers.
     * Can be used to customize tags for each timer, configure individual SLAs, and so on.
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.metrics.micrometer.MicrometerMetricsConfig.timers)
     */
    public fun timers(block: Timer.Builder.(ApplicationCall, Throwable?) -> Unit) {
        timerBuilder = block
    }

    /**
     * Adds a filter to exclude certain calls from metrics collection.
     * When filters are configured, a call must match at least one filter to be recorded.
     * If no filters are configured, all calls are recorded.
     *
     * Example:
     * ```kotlin
     * install(MicrometerMetrics) {
     *     registry = prometheusMeterRegistry
     *     filter { call -> call.request.uri !in setOf("/health", "/metrics") }
     * }
     * ```
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.metrics.micrometer.MicrometerMetricsConfig.filter)
     */
    public fun filter(predicate: (ApplicationCall) -> Boolean) {
        filters.add(predicate)
    }

    internal var transformRoute: (RoutingNode) -> String = { it.path }

    /**
     * Configures mapping function for the route label string of the [CallMeasure].
     * Defaults to [RoutingNode.path].
     *
     * **Examples:**
     *
     * Use the toString() function of the RoutingNode:
     * ```kotlin
     * transformRoute {
     *    it.toString()
     * }
     * ```
     *
     * Remove a prefix from the path:
     * ```kotlin
     * transformRoute {
     *     it.path.removePrefix("/path/prefix")
     * }
     * ```
     *
     * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.metrics.micrometer.MicrometerMetricsConfig.transformRoute)
     */
    public fun transformRoute(block: (RoutingNode) -> String) {
        transformRoute = block
    }
}

/**
 * A plugin that enables Micrometer metrics in your Ktor server application and
 * allows you to choose the required monitoring system, such as Prometheus, JMX, Elastic, and so on.
 * By default, Ktor exposes metrics for monitoring HTTP requests and a set of low-level metrics for monitoring the JVM.
 * You can customize these metrics or create new ones.
 *
 * You can learn more from [Micrometer metrics](https://ktor.io/docs/micrometer-metrics.html).
 *
 * [Report a problem](https://ktor.io/feedback/?fqname=io.ktor.server.metrics.micrometer.MicrometerMetrics)
 */
public val MicrometerMetrics: ApplicationPlugin<MicrometerMetricsConfig> =
    createApplicationPlugin("MicrometerMetrics", ::MicrometerMetricsConfig) {

        if (pluginConfig.metricName.isBlank()) {
            throw IllegalArgumentException("Metric name should be defined")
        }

        val metricName = pluginConfig.metricName
        val activeRequestsGaugeName = "$metricName.active"
        val registry = pluginConfig.registry
        val filters = pluginConfig.filters
        val monitoredHttpMethods = pluginConfig.monitoredHttpMethods

        if (pluginConfig.registerDistributionStatisticConfig) {
            registry.config().meterFilter(object : MeterFilter {
                override fun configure(id: Meter.Id, config: DistributionStatisticConfig): DistributionStatisticConfig =
                    if (id.name == metricName) pluginConfig.distributionStatisticConfig.merge(config) else config
            })
        }

        val active = registry.gauge(activeRequestsGaugeName, AtomicInteger(0))
        val measureKey = AttributeKey<CallMeasure>("micrometerMetrics")

        fun Timer.Builder.addDefaultTags(call: ApplicationCall, throwable: Throwable?): Timer.Builder {
            val route = call.attributes[measureKey].route
                ?: if (pluginConfig.distinctNotRegisteredRoutes) call.request.path() else "n/a"
            tags(
                listOf(
                    of("address", call.request.local.let { "${it.localHost}:${it.localPort}" }),
                    of("method", call.request.httpMethod.value),
                    of("route", route),
                    of("status", call.response.status()?.value?.toString() ?: "n/a"),
                    of("throwable", throwable?.let { it::class.qualifiedName } ?: "n/a")
                )
            )
            return this
        }

        pluginConfig.meterBinders.forEach { it.bindTo(pluginConfig.registry) }

        @OptIn(InternalAPI::class)
        on(Metrics) { call ->
            if (call.request.httpMethod in monitoredHttpMethods && (filters.isEmpty() || filters.any { it(call) })) {
                active.incrementAndGet()
                call.attributes.put(measureKey, CallMeasure(Timer.start(registry)))
            }
        }

        on(ResponseSent) { call ->
            call.attributes.getOrNull(measureKey)?.let { measure ->
                active.decrementAndGet()
                measure.timer.stop(
                    Timer.builder(metricName)
                        .addDefaultTags(call, measure.throwable)
                        .apply { pluginConfig.timerBuilder(this, call, measure.throwable) }
                        .register(registry)
                )
            }
        }

        on(CallFailed) { call, cause ->
            call.attributes.getOrNull(measureKey)?.throwable = cause
            throw cause
        }

        application.monitor.subscribe(RoutingRoot.RoutingCallStarted) { call ->
            call.attributes.getOrNull(measureKey)?.let { measure ->
                measure.route = pluginConfig.transformRoute(call.route)
            }
        }
    }

private data class CallMeasure(
    val timer: Timer.Sample,
    var route: String? = null,
    var throwable: Throwable? = null
)

// ManagementFactory might not be available. For example, on Android
private val isManagementFactoryAvailable: Boolean by lazy {
    try {
        Class.forName("java.lang.management.ManagementFactory")
        true
    } catch (_: ClassNotFoundException) {
        false
    }
}
