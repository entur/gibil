package subscription

import org.entur.siri21.util.SiriXml
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import uk.org.siri.siri21.Siri
import kotlinx.coroutines.runBlocking
import subscription.helper.SubscriptionHttpHelper
import subscription.model.SiriDataType
import subscription.model.Subscription
import subscription.repository.FlightStateCache
import org.springframework.stereotype.Component
import service.FlightAggregationService
import service.serviceJourney.ServiceJourneyResolver
import siri.SiriETMapper
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

private val LOG: Logger = LoggerFactory.getLogger(SubscriptionManager::class.java)

/**
 * Manages SIRI subscriptions, including adding, terminating, and pushing updates to subscribers.
 */
@Component
class SubscriptionManager(
    private val subscriptionHttpHelper: SubscriptionHttpHelper,
    private val siriETMapper: SiriETMapper,
    private val flightAggregationService: FlightAggregationService,
    private val flightStateCache: FlightStateCache,
    private val serviceJourneyResolver: ServiceJourneyResolver
) {
    private val subscriptions = ConcurrentHashMap<String, Subscription>()
    // Counted separately, so that a working heartbeat does not hide failing pushes.
    private val pushFailures = ConcurrentHashMap<String, Int>()
    private val heartbeatFailures = ConcurrentHashMap<String, Int>()
    private val heartbeatExecutors = ConcurrentHashMap<String, ScheduledExecutorService>()


    companion object {
        private const val MAX_FAILED_COUNTER = 5
    }

    /**
     * Pushes SIRI data to all subscribers that are subscribed to the relevant data type.
     * @param siri The SIRI data to be pushed to subscribers.
     * @return true if every subscriber accepted the data, false if it must be sent again.
     */
    fun pushSiriToSubscribers(siri: Siri): Boolean {
        LOG.info("Pushing data to {} subscribers.", subscriptions.size)
        var allDelivered = true
        if (siri.serviceDelivery.estimatedTimetableDeliveries.isNotEmpty()) {
            for (subscription in subscriptions.values) {
                if (subscription.subscriptionType == SiriDataType.ESTIMATED_TIMETABLE && !deliver(subscription, siri)) {
                    allDelivered = false
                }
            }
        }
        return allDelivered
    }

    /**
     * Posts [siri] to one subscriber and counts consecutive failures. [SubscriptionHttpHelper.postData]
     * does not throw, so the response code is the only sign of a failed delivery.
     */
    private fun deliver(subscription: Subscription, siri: Siri): Boolean {
        val subscriptionId = subscription.subscriptionId
        val responseCode = subscriptionHttpHelper.postData(subscription.address, SiriXml.toXml(siri))
        if (responseCode in 200..299) {
            pushFailures.remove(subscriptionId)
            return true
        }
        val failures = pushFailures.merge(subscriptionId, 1, Int::plus)
        LOG.warn(
            "Failed to push SIRI data to subscription {} at address {} (response: {}, failure count: {})",
            subscriptionId, subscription.address, responseCode, failures
        )
        return false
    }

    /**
     * Adds a new subscription and initializes a heartbeat for it. It also sends an initial delivery of SIRI data to the subscriber.
     * If the initial delivery fails, the flights are dropped from the cache so that the next poll sends them again.
     * @param subscription The subscription to be added. Based on subscription.kt model.
     */
    fun addSubscription(subscription: Subscription) {
        LOG.info("Adding subscription: {}", subscription)
        clearFailures(subscription.subscriptionId)
        subscriptions[subscription.subscriptionId] = subscription
        initHeartbeat(subscription)

        when (subscription.subscriptionType) {
            SiriDataType.ESTIMATED_TIMETABLE -> {
                val initialData = flightAggregationService.buildUnifiedFlights()
                val resolvedInitialData = serviceJourneyResolver.resolve(initialData)
                flightStateCache.populateCache(resolvedInitialData)
                if (!deliver(subscription, siriETMapper.mapUnifiedFlightsToSiri(resolvedInitialData))) {
                    flightStateCache.forget(resolvedInitialData)
                }
            }
        }
        LOG.info("Added subscription: {}, now have {} subscriptions", subscription, subscriptions.size)
    }

    /**
     * Terminates a subscription by its ID, removing it from the active subscriptions and stopping its heartbeat.
     * It also resets the failure counters for that subscription.
     * @param subscriptionId The ID of the subscription to be terminated as a string.
     */
    fun terminateSubscription(subscriptionId: String) {
        subscriptions.remove(subscriptionId)
        clearFailures(subscriptionId)
        stopHeartbeat(subscriptionId)
        LOG.info("Subscription terminated: {}", subscriptionId)
    }

    /**
     * Stops the heartbeat for a given subscription ID by shutting down the associated executor service
     * and removing it from the map.
     * @param subscriptionId The ID of the subscription for which to stop the heartbeat as a string.
     */
    private fun stopHeartbeat(subscriptionId: String) {
        heartbeatExecutors[subscriptionId]?.shutdown()
        heartbeatExecutors.remove(subscriptionId)
    }

    /**
     * Initializes a heartbeat for a subscription by scheduling a task that periodically
     * sends a heartbeat message to the subscriber's address.
     * If the heartbeat fails, it increments the heartbeat failure counter for that subscription; a success resets it.
     * After [MAX_FAILED_COUNTER] consecutive failed heartbeats or pushes, the subscription is terminated.
     * @param subscription The subscription for which to initialize the heartbeat. Based on subscription.kt model
     */
    private fun initHeartbeat(subscription: Subscription) {
        val heartbeatExecutorService = Executors.newSingleThreadScheduledExecutor()
        heartbeatExecutorService.scheduleAtFixedRate(
            {
                try {
                    if (hasFailed(subscription)) {
                        LOG.warn("Subscription {} has failed {} times in a row, removing.", subscription, MAX_FAILED_COUNTER)
                        terminateSubscription(subscription.subscriptionId)
                    } else {
                        LOG.info("Posting heartbeat to {}", subscription)
                        val responseCode = runBlocking { subscriptionHttpHelper.postHeartbeat(subscription.address, subscription.subscriptionId) }
                        if (responseCode != 200) {
                            markHeartbeatFailed(subscription)
                        } else {
                            heartbeatFailures.remove(subscription.subscriptionId)
                        }
                        LOG.info("Posted heartbeat to {}", subscription)
                    }
                } catch (e: Exception) {
                    markHeartbeatFailed(subscription)
                    LOG.warn("Post heartbeat to {} failed with {}.", subscription, e.message)
                }
            },
            subscription.heartbeatInterval.seconds,
            subscription.heartbeatInterval.seconds,
            TimeUnit.SECONDS
        )

        LOG.info("Adding heartbeat for subscription {} every {} s", subscription, subscription.heartbeatInterval.seconds)
        heartbeatExecutors[subscription.subscriptionId]?.shutdown()
        heartbeatExecutors.remove(subscription.subscriptionId)
        heartbeatExecutors[subscription.subscriptionId] = heartbeatExecutorService
    }

    /**
     * Increments the heartbeat failure counter for a given subscription.
     * @param subscription The subscription for which to mark a failure. Based on subscription.kt model.
     */
    private fun markHeartbeatFailed(subscription: Subscription) {
        heartbeatFailures.merge(subscription.subscriptionId, 1, Int::plus)
    }

    /** Resets both failure counters, so that a new or removed subscription leaves no old failures behind. */
    private fun clearFailures(subscriptionId: String) {
        pushFailures.remove(subscriptionId)
        heartbeatFailures.remove(subscriptionId)
    }

    /**
     * Checks if a subscription has reached the maximum number of consecutive failed pushes or heartbeats.
     * @param subscription The subscription to check for failure status. Based on subscription.kt model.
     * @return true if the subscription has failed too many times, false otherwise.
     */
    private fun hasFailed(subscription: Subscription): Boolean {
        val id = subscription.subscriptionId
        return maxOf(pushFailures[id] ?: 0, heartbeatFailures[id] ?: 0) >= MAX_FAILED_COUNTER
    }
}