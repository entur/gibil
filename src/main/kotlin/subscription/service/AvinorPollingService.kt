package subscription.service

import subscription.repository.FlightStateCache
import org.slf4j.LoggerFactory
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Service
import service.FlightAggregationService
import service.serviceJourney.ServiceJourneyResolver
import siri.SiriETMapper
import subscription.SubscriptionManager

private val LOG = LoggerFactory.getLogger(AvinorPollingService::class.java)

/**
 * Service responsible for polling Avinor data, detecting changes, and pushing updates to subscribers.
 */
@Service
class AvinorPollingService(
    private val flightAggregationService: FlightAggregationService,
    private val flightStateCache: FlightStateCache,
    private val serviceJourneyResolver: ServiceJourneyResolver,
    private val siriETMapper: SiriETMapper,
    private val subscriptionManager: SubscriptionManager
) {


    /**
     * Scheduled method that runs every 2 minutes after an initial delay of 7 minutes.
     * It fetches the latest flight data with the FlightAggregationService and compares it to the cached flight states in FlightStateCache.
     * If there are changes, it maps the changed flights to SIRI format using SiriETMapper and pushes the updates to subscribers via SubscriptionManager.
     * The initial delay is put to 7 minutes to allow the application and subscription to restart before it starts doing any API calls.
     * */
    @Scheduled(fixedRate = 120000, initialDelay = 420000)
    fun pollAndPushUpdates() {
        LOG.info("Starting Avinor data poll cycle")
        LOG.info("Starting poll cycle. Cache size: {}", flightStateCache.getCacheSize())

        try {
            val allFlights = flightAggregationService.buildUnifiedFlights()
            LOG.info("Fetched {} flights", allFlights.size)
            // Cleaning cache before filtering to avoid removing entries that were just added.
            flightStateCache.cleanCache(allFlights.map { flightStateCache.cacheKey(it) }.toSet())
            val changedFlights = flightStateCache.filterChanged(allFlights)

            if (changedFlights.isNotEmpty()) {
                LOG.info("Detected {} changed flights out of {}", changedFlights.size, allFlights.size)

                // filterChanged has already cached the new state, so drop it again if the update did not reach everyone.
                var delivered = false
                try {
                    val resolved = serviceJourneyResolver.resolve(changedFlights)
                    val siri = siriETMapper.mapUnifiedFlightsToSiri(resolved)
                    delivered = subscriptionManager.pushSiriToSubscribers(siri)
                } finally {
                    if (!delivered) flightStateCache.forget(changedFlights)
                }
            } else {
                LOG.debug("No flight changes detected")
            }
        } catch (e: Exception) {
            LOG.error("Error during poll cycle: ${e.message}", e)
        }
    }
}