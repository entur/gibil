package subscription.service

import io.mockk.*
import io.mockk.impl.annotations.MockK
import io.mockk.junit5.MockKExtension
import subscriptiontest.service.ServiceTestHelper
import model.UnifiedFlight
import subscription.repository.FlightStateCache
import subscription.service.AvinorPollingService
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import service.FlightAggregationService
import service.serviceJourney.ServiceJourneyResolver
import siri.SiriETMapper
import subscription.SubscriptionManager
import uk.org.siri.siri21.Siri

@ExtendWith(MockKExtension::class)
class AvinorPollingServiceTest {

    @MockK lateinit var flightAggregationService: FlightAggregationService
    @MockK lateinit var flightStateCache: FlightStateCache
    @MockK lateinit var serviceJourneyResolver: ServiceJourneyResolver
    @MockK lateinit var siriETMapper: SiriETMapper
    @MockK lateinit var subscriptionManager: SubscriptionManager

    private lateinit var service: AvinorPollingService

    @BeforeEach
    fun setup() {
        service = AvinorPollingService(
            flightAggregationService,
            flightStateCache,
            serviceJourneyResolver,
            siriETMapper,
            subscriptionManager
        )
        every { serviceJourneyResolver.resolve(any()) } answers { firstArg() }
        // Shared stubs used in most tests
        every { flightStateCache.getCacheSize() } returns 1
        every { flightStateCache.cacheKey(any()) } answers {
            val flight = firstArg<UnifiedFlight>()
            "${flight.flightId}_${flight.date}"
        }
        every { flightStateCache.cleanCache(any()) } just Runs
    }

    @Test
    fun `should map and push when changes are detected`() {
        val flights = listOf(ServiceTestHelper.mockFlight("WF844", "2026-02-26"))
        val siriPayload = mockk<Siri>()

        every { flightAggregationService.buildUnifiedFlights() } returns flights
        every { flightStateCache.filterChanged(flights) } returns flights
        every { siriETMapper.mapUnifiedFlightsToSiri(flights) } returns siriPayload
        every { subscriptionManager.pushSiriToSubscribers(siriPayload) } returns true

        service.pollAndPushUpdates()

        verify { siriETMapper.mapUnifiedFlightsToSiri(flights) }
        verify { subscriptionManager.pushSiriToSubscribers(siriPayload) }
    }

    @Test
    fun `should not push when no changes are detected`() {
        val flights = listOf(ServiceTestHelper.mockFlight("WF844", "2026-02-26"))

        every { flightAggregationService.buildUnifiedFlights() } returns flights
        every { flightStateCache.filterChanged(flights) } returns emptyList()

        service.pollAndPushUpdates()

        verify(exactly = 0) { siriETMapper.mapUnifiedFlightsToSiri(any()) }
        verify(exactly = 0) { subscriptionManager.pushSiriToSubscribers(any()) }
    }

    @Test
    fun `should clean cache before filtering`() {
        val flights = listOf(ServiceTestHelper.mockFlight("WF844", "2026-02-26"))

        every { flightAggregationService.buildUnifiedFlights() } returns flights
        every { flightStateCache.filterChanged(flights) } returns emptyList()

        service.pollAndPushUpdates()

        verifyOrder {
            flightStateCache.cleanCache(any())
            flightStateCache.filterChanged(any())
        }
    }

    @Test
    fun `should clean cache with correct keys`() {
        val flight = ServiceTestHelper.mockFlight("WF844", "2026-02-26")
        val flights = listOf(flight)

        every { flightAggregationService.buildUnifiedFlights() } returns flights
        every { flightStateCache.filterChanged(flights) } returns emptyList()

        service.pollAndPushUpdates()

        verify { flightStateCache.cleanCache(setOf("WF844_2026-02-26")) }
    }

    @Test
    fun `should not throw when fetchUnifiedFlights throws`() {
        every { flightAggregationService.buildUnifiedFlights() } throws RuntimeException("API down")

        assertDoesNotThrow { service.pollAndPushUpdates() }
    }

    @Test
    fun `should not push when fetchUnifiedFlights throws`() {
        every { flightAggregationService.buildUnifiedFlights() } throws RuntimeException("API down")

        service.pollAndPushUpdates()

        verify(exactly = 0) { subscriptionManager.pushSiriToSubscribers(any()) }
    }

    @Test
    fun `should handle empty flight list without pushing`() {
        every { flightAggregationService.buildUnifiedFlights() } returns emptyList()
        every { flightStateCache.filterChanged(emptyList()) } returns emptyList()

        service.pollAndPushUpdates()

        verify { flightStateCache.cleanCache(emptySet()) }
        verify(exactly = 0) { subscriptionManager.pushSiriToSubscribers(any()) }
    }

    @Test
    fun `should only push changed flights, not all flights`() {
        val unchanged = ServiceTestHelper.mockFlight("WF100", "2026-02-26")
        val changed = ServiceTestHelper.mockFlight("WF844", "2026-02-26")
        val allFlights = listOf(unchanged, changed)
        val siriPayload = mockk<Siri>()

        every { flightAggregationService.buildUnifiedFlights() } returns allFlights
        every { flightStateCache.filterChanged(allFlights) } returns listOf(changed)
        every { siriETMapper.mapUnifiedFlightsToSiri(listOf(changed)) } returns siriPayload
        every { subscriptionManager.pushSiriToSubscribers(siriPayload) } returns true

        service.pollAndPushUpdates()

        verify { siriETMapper.mapUnifiedFlightsToSiri(listOf(changed)) }
        verify(exactly = 0) { siriETMapper.mapUnifiedFlightsToSiri(allFlights) }
    }

    @Test
    fun `should send flights again on next poll until push succeeds`() {
        val flights = listOf(ServiceTestHelper.mockFlight("WF844", "2026-02-26"))
        val pollingService = AvinorPollingService(
            flightAggregationService, FlightStateCache(false), serviceJourneyResolver, siriETMapper, subscriptionManager
        )
        every { flightAggregationService.buildUnifiedFlights() } returns flights
        every { siriETMapper.mapUnifiedFlightsToSiri(flights) } returns mockk()
        every { subscriptionManager.pushSiriToSubscribers(any()) } returnsMany listOf(false, true)

        repeat(3) { pollingService.pollAndPushUpdates() }

        verify(exactly = 2) { subscriptionManager.pushSiriToSubscribers(any()) }
    }

    @Test
    fun `should send flights again on next poll when mapping throws`() {
        val flights = listOf(ServiceTestHelper.mockFlight("WF844", "2026-02-26"))
        every { flightAggregationService.buildUnifiedFlights() } returns flights
        every { flightStateCache.filterChanged(flights) } returns flights
        every { flightStateCache.forget(flights) } just Runs
        every { siriETMapper.mapUnifiedFlightsToSiri(flights) } throws RuntimeException("mapping failed")

        service.pollAndPushUpdates()

        verify(exactly = 1) { flightStateCache.forget(flights) }
    }
}