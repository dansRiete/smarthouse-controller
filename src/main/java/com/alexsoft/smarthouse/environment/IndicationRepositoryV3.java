package com.alexsoft.smarthouse.environment;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

public interface IndicationRepositoryV3 extends JpaRepository<IndicationV3, Integer> {
    List<IndicationV3> findByLocationIdInAndUtcTimeIsAfterAndMeasurementType(List<String> locationIds, LocalDateTime utc, String measurementType);
    Optional<IndicationV3> findTopByLocationIdAndMeasurementTypeOrderByUtcTimeDesc(String locationId, String measurementType);
    Optional<IndicationV3> findTopByLocationIdAndMeasurementTypeAndUtcTimeAfterOrderByUtcTimeDesc(
            String locationId, String measurementType, LocalDateTime after);
    Optional<IndicationV3> findTopByLocationIdAndMeasurementTypeAndValueLessThanAndUtcTimeAfterOrderByUtcTimeDesc(
            String locationId, String measurementType, Double value, LocalDateTime after);
    List<IndicationV3> findByUtcTimeBetween(LocalDateTime startDate, LocalDateTime endDate);
    List<IndicationV3> findByLocalTimeBetweenAndMeasurementType(LocalDateTime startDate, LocalDateTime endDate, String measurementType);

    @Query("select avg(i.value) from IndicationV3 i where i.locationId in :locationIds and i.utcTime > :after and i.measurementType = :measurementType")
    Optional<Double> findAvgValueByLocationIdInAndUtcTimeAfterAndMeasurementType(
            @Param("locationIds") List<String> locationIds,
            @Param("after") LocalDateTime after,
            @Param("measurementType") String measurementType);

    @Query("select min(i.utcTime) from IndicationV3 i")
    LocalDateTime findMinUtcTime();

    @Query("select max(i.utcTime) from IndicationV3 i")
    LocalDateTime findMaxUtcTime();

    @Query(value = """
            SELECT (floor(extract(epoch FROM (utc_time AT TIME ZONE 'UTC')) / :bucketSeconds) * :bucketSeconds)::bigint AS bucket_sec,
                   avg(value) AS avg_val
            FROM main.indication_v3
            WHERE location_id = :locationId
              AND measurement_type = :measurementType
              AND utc_time >= :after
              AND utc_time <= :before
              AND value IS NOT NULL
            GROUP BY bucket_sec
            ORDER BY bucket_sec ASC
            """, nativeQuery = true)
    List<Object[]> findBucketedAverages(
            @Param("locationId") String locationId,
            @Param("measurementType") String measurementType,
            @Param("after") LocalDateTime after,
            @Param("before") LocalDateTime before,
            @Param("bucketSeconds") long bucketSeconds);
}
