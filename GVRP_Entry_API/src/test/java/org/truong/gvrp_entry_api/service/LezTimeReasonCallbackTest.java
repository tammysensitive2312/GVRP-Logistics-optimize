package org.truong.gvrp_entry_api.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.Spy;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.ApplicationEventPublisher;
import org.truong.gvrp_entry_api.dto.request.EngineCallbackRequest;
import org.truong.gvrp_entry_api.entity.Branch;
import org.truong.gvrp_entry_api.entity.Fleet;
import org.truong.gvrp_entry_api.entity.OptimizationJob;
import org.truong.gvrp_entry_api.entity.Order;
import org.truong.gvrp_entry_api.entity.Route;
import org.truong.gvrp_entry_api.entity.RouteStop;
import org.truong.gvrp_entry_api.entity.Solution;
import org.truong.gvrp_entry_api.entity.UnassignedOrder;
import org.truong.gvrp_entry_api.entity.User;
import org.truong.gvrp_entry_api.entity.Vehicle;
import org.truong.gvrp_entry_api.entity.enums.LezStatus;
import org.truong.gvrp_entry_api.entity.enums.LocationType;
import org.truong.gvrp_entry_api.entity.enums.OptimizationJobStatus;
import org.truong.gvrp_entry_api.repository.BranchZoneRepository;
import org.truong.gvrp_entry_api.repository.BranchZoneRuleRepository;
import org.truong.gvrp_entry_api.repository.OptimizationJobRepository;
import org.truong.gvrp_entry_api.repository.OrderRepository;
import org.truong.gvrp_entry_api.repository.ParetoCandidateRepository;
import org.truong.gvrp_entry_api.repository.RouteRepository;
import org.truong.gvrp_entry_api.repository.RouteStopRepository;
import org.truong.gvrp_entry_api.repository.SolutionRepository;
import org.truong.gvrp_entry_api.repository.VehiclePermitRepository;
import org.truong.gvrp_entry_api.repository.VehicleRepository;
import org.truong.gvrp_entry_api.repository.ZoneRuleTemplateRepository;
import org.truong.gvrp_entry_api.service.lez.CompiledRestrictions;
import org.truong.gvrp_entry_api.service.lez.RestrictionCompiler;
import org.truong.gvrp_entry_api.service.lez.RouteComplianceService;
import org.truong.gvrp_entry_api.service.orders.OrderStatusTransitionService;

import java.time.LocalTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.truong.gvrp_entry_api.service.lez.LezFixtures.WEDNESDAY;
import static org.truong.gvrp_entry_api.service.lez.LezFixtures.allDay;
import static org.truong.gvrp_entry_api.service.lez.LezFixtures.compilation;
import static org.truong.gvrp_entry_api.service.lez.LezFixtures.partial;
import static org.truong.gvrp_entry_api.service.lez.LezFixtures.point;
import static org.truong.gvrp_entry_api.service.lez.LezFixtures.square;
import static org.truong.gvrp_entry_api.service.lez.LezFixtures.zone;

/**
 * LEZ-002 AC-008: the engine's LEZ_TIME_RESTRICTED code on the completion callback.
 * Same DB-free fixture as {@code OptimizationCallbackServiceLezTest}; the materializer
 * allow-list is tested on a real {@link EnginePlanMaterializer}.
 */
@ExtendWith(MockitoExtension.class)
class LezTimeReasonCallbackTest {

    private static final Long BRANCH = 1L;
    private static final Long JOB = 5L;
    private static final long VEHICLE = 7L;

    @Mock private OptimizationJobRepository jobRepository;
    @Mock private SolutionRepository solutionRepository;
    @Mock private RouteRepository routeRepository;
    @Mock private RouteStopRepository routeStopRepository;
    @Mock private OrderRepository orderRepository;
    @Mock private VehicleRepository vehicleRepository;
    @Mock private ParetoCandidateRepository paretoCandidateRepository;
    @Mock private EmailService emailService;
    @Spy private ObjectMapper objectMapper = new ObjectMapper().findAndRegisterModules();
    @Mock private EnginePlanMaterializer enginePlanMaterializer;
    @Mock private ApplicationEventPublisher eventPublisher;
    @Mock private JobStatusUpdater jobStatusUpdater;
    @Mock private OrderStatusTransitionService orderStatusTransitionService;

    @Mock private BranchZoneRepository zoneRepository;
    @Mock private BranchZoneRuleRepository zoneRuleRepository;
    @Mock private ZoneRuleTemplateRepository ruleTemplateRepository;
    @Mock private VehiclePermitRepository permitRepository;

    private OptimizationCallbackService service;

    private RouteComplianceService complianceService;
    private Branch branch;
    private Vehicle vehicle;
    private Order orderInsideZone;
    private Order orderOutsideZone;

    @BeforeEach
    void setUp() {
        complianceService = new RouteComplianceService(
                new RestrictionCompiler(zoneRepository, zoneRuleRepository, ruleTemplateRepository,
                        permitRepository),
                objectMapper);
        service = new OptimizationCallbackService(
                jobRepository,
                solutionRepository,
                routeRepository,
                routeStopRepository,
                orderRepository,
                vehicleRepository,
                paretoCandidateRepository,
                emailService,
                objectMapper,
                enginePlanMaterializer,
                eventPublisher,
                jobStatusUpdater,
                orderStatusTransitionService,
                complianceService);

        branch = Branch.builder().id(BRANCH).name("Branch 1").build();
        vehicle = Vehicle.builder().id(VEHICLE).fleet(Fleet.builder().branch(branch).build()).build();
        orderInsideZone = Order.builder().id(11L).branch(branch).deliveryDate(WEDNESDAY).build();
        orderOutsideZone = Order.builder().id(12L).branch(branch).deliveryDate(WEDNESDAY).build();
    }

    // ---------- fixtures ----------

    private OptimizationJob job(String snapshot) {
        return OptimizationJob.builder()
                .id(JOB)
                .branch(branch)
                .createdBy(User.builder().id(2L).build())
                .status(OptimizationJobStatus.PROCESSING)
                .lezSnapshot(snapshot)
                .build();
    }

    private EngineCallbackRequest.RouteData routeDataFor(Long orderId) {
        EngineCallbackRequest.StopData stop = new EngineCallbackRequest.StopData();
        stop.setType("ORDER");
        stop.setOrderId(orderId);
        stop.setSequenceNumber(1);

        EngineCallbackRequest.RouteData route = new EngineCallbackRequest.RouteData();
        route.setVehicleId(VEHICLE);
        route.setRouteOrder(1);
        route.setStops(List.of(stop));
        return route;
    }

    private EngineCallbackRequest.UnassignedOrderData unassignedData(Long orderId, String reason) {
        EngineCallbackRequest.UnassignedOrderData data = new EngineCallbackRequest.UnassignedOrderData();
        data.setOrderId(orderId);
        data.setReason(reason);
        return data;
    }

    private EngineCallbackRequest.CompletionCallback callback(
            EngineCallbackRequest.SolutionData solutionData) {
        EngineCallbackRequest.CompletionCallback callback = new EngineCallbackRequest.CompletionCallback();
        callback.setJobId(JOB);
        callback.setSolution(solutionData);
        return callback;
    }

    /** One zone covering order 11 and the single vehicle banned all day. */
    private String snapshotWithAllDayBan() {
        CompiledRestrictions restrictions = compilation("snapshot-hash",
                zone("Z1", square(106.005, 9.995, 106.015, 10.005)),
                allDay(VEHICLE, "Z1"));
        restrictions.getOrderZones().put(11L, List.of("Z1"));
        return complianceService.writeSnapshot(restrictions);
    }

    private void stubCommon(OptimizationJob job, String engineReason, String engineCode) {
        when(jobRepository.findById(JOB)).thenReturn(Optional.of(job));
        when(solutionRepository.findByJobId(JOB)).thenReturn(Optional.empty());
        when(solutionRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));
        when(jobRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        when(orderRepository.findAllById(any()))
                .thenReturn(List.of(orderInsideZone, orderOutsideZone));
        when(vehicleRepository.findAllById(any())).thenReturn(List.of(vehicle));

        when(enginePlanMaterializer.buildRoute(any(), any(), any(), any())).thenAnswer(inv -> {
            Solution solution = inv.getArgument(0);
            return Route.builder()
                    .solution(solution)
                    .vehicle(vehicle)
                    .routeOrder(1)
                    .segments(new ArrayList<>())
                    .build();
        });
        when(enginePlanMaterializer.buildStop(any(), any(), any())).thenReturn(List.of(
                RouteStop.builder()
                        .sequenceNumber(1)
                        .type(LocationType.ORDER)
                        .order(orderInsideZone)
                        .location(point(10.0, 106.010))
                        .arrivalTime(LocalTime.of(10, 0))
                        .departureTime(LocalTime.of(10, 10))
                        .build()));
        when(enginePlanMaterializer.buildUnassignedOrder(any(), any(), any()))
                .thenAnswer(inv -> List.of(
                        UnassignedOrder.builder()
                                .order(orderOutsideZone)
                                .reason(engineReason)
                                .reasonCode(engineCode)
                                .build()));
    }

    private EngineCallbackRequest.SolutionData solutionData() {
        EngineCallbackRequest.SolutionData solutionData = new EngineCallbackRequest.SolutionData();
        solutionData.setRoutes(List.of(routeDataFor(11L)));
        solutionData.setUnassignedOrders(List.of(unassignedData(12L, "engine said no")));
        solutionData.setServedOrders(1);
        solutionData.setUnservedOrders(1);
        return solutionData;
    }

    private Solution savedSolution() {
        org.mockito.ArgumentCaptor<Solution> captor =
                org.mockito.ArgumentCaptor.forClass(Solution.class);
        verify(solutionRepository).save(captor.capture());
        return captor.getValue();
    }

    // ---------- AC-008 ----------

    private CompiledRestrictions zoneWith(CompiledRestrictions.VehicleRestriction verdict) {
        CompiledRestrictions restrictions = compilation("snapshot-hash",
                zone("Z1", square(106.005, 9.995, 106.015, 10.005), "Old Quarter"), verdict);
        restrictions.getOrderZones().put(11L, List.of("Z1"));
        restrictions.getOrderZones().put(12L, List.of("Z1"));
        return restrictions;
    }

    private UnassignedOrder onlyRow() {
        List<UnassignedOrder> rows = savedSolution().getUnassignedOrders();
        assertThat(rows).hasSize(1);
        return rows.get(0);
    }

    @Test
    void timeRestrictedCode_keepsTheCode_andNamesTheZone() {
        lenient().when(zoneRepository.findByBranchIdOrderByIdAsc(BRANCH)).thenReturn(List.of());
        stubCommon(job(complianceService.writeSnapshot(zoneWith(partial(VEHICLE, "Z1", new int[]{480, 600})))),
                "engine screening text", RouteComplianceService.LEZ_TIME_RESTRICTED);

        service.handleCompletion(callback(solutionData()));

        UnassignedOrder row = onlyRow();
        assertThat(row.getReasonCode()).isEqualTo(RouteComplianceService.LEZ_TIME_RESTRICTED);
        assertThat(row.getReason()).contains("\"Old Quarter\"").doesNotContain("engine screening text");
    }

    @Test
    void noCompliantVehicle_winsOverTheEngineCode() {
        lenient().when(zoneRepository.findByBranchIdOrderByIdAsc(BRANCH)).thenReturn(List.of());
        stubCommon(job(complianceService.writeSnapshot(zoneWith(allDay(VEHICLE, "Z1")))),
                "engine screening text", RouteComplianceService.LEZ_TIME_RESTRICTED);

        service.handleCompletion(callback(solutionData()));

        assertThat(onlyRow().getReasonCode()).isEqualTo(RouteComplianceService.LEZ_NO_COMPLIANT_VEHICLE);
    }

    @Test
    void materializer_storesOnlyKnownEngineCodes() {
        EnginePlanMaterializer materializer = new EnginePlanMaterializer(null);
        java.util.Map<Long, Order> orders = java.util.Map.of(12L, orderOutsideZone);

        EngineCallbackRequest.UnassignedOrderData known = unassignedData(12L, "r");
        known.setReasonCode(RouteComplianceService.LEZ_TIME_RESTRICTED);
        EngineCallbackRequest.UnassignedOrderData unknown = unassignedData(12L, "r");
        unknown.setReasonCode("SOMETHING_ELSE");

        assertThat(materializer.buildUnassignedOrder(null, List.of(known), orders).get(0).getReasonCode())
                .isEqualTo(RouteComplianceService.LEZ_TIME_RESTRICTED);
        assertThat(materializer.buildUnassignedOrder(null, List.of(unknown), orders).get(0).getReasonCode())
                .isNull();
        assertThat(materializer.buildUnassignedOrder(null, List.of(unassignedData(12L, "r")), orders)
                .get(0).getReasonCode()).isNull();
    }
}
