package com.alexsoft.smarthouse.environment;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.web.client.RestTemplate;

import java.net.URI;
import java.time.LocalDateTime;
import java.time.ZoneId;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.notNullValue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class WeatherForecastServiceTest {

    @Mock
    RestTemplate restTemplate;

    private static final String SAMPLE_OPEN_METEO_JSON = """
            {
              "current": {
                "time": "2026-12-13T22:30",
                "temperature_2m": 24.6,
                "apparent_temperature": 25.1,
                "relative_humidity_2m": 82,
                "is_day": 0,
                "weather_code": 2,
                "wind_speed_10m": 11.4,
                "wind_direction_10m": 135
              },
              "hourly": {
                "time": [
                  "2026-12-13T21:00", "2026-12-13T22:00", "2026-12-13T23:00",
                  "2026-12-14T00:00", "2026-12-14T01:00", "2026-12-14T02:00",
                  "2026-12-14T03:00", "2026-12-14T04:00", "2026-12-14T05:00",
                  "2026-12-14T06:00", "2026-12-14T07:00", "2026-12-14T08:00",
                  "2026-12-14T09:00", "2026-12-14T10:00", "2026-12-14T11:00",
                  "2026-12-14T12:00", "2026-12-14T13:00", "2026-12-14T14:00"
                ],
                "temperature_2m": [25.0, 24.6, 24.2, 23.8, 23.5, 23.2, 22.9, 22.6, 22.4, 22.2, 22.5, 23.4, 24.8, 26.0, 26.8, 27.2, 27.5, 27.4],
                "relative_humidity_2m": [80, 82, 84, 85, 86, 86, 85, 84, 82, 80, 76, 72, 68, 65, 63, 62, 61, 62],
                "precipitation_probability": [10, 15, 20, 25, 30, 35, 40, 45, 50, 35, 20, 15, 10, 10, 15, 20, 25, 20],
                "weather_code": [2, 2, 3, 3, 3, 61, 61, 61, 80, 3, 2, 1, 1, 0, 0, 2, 2, 2],
                "is_day": [0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1, 1, 1, 1, 1, 1, 1, 1]
              },
              "daily": {
                "time": ["2026-12-13", "2026-12-14", "2026-12-15", "2026-12-16", "2026-12-17", "2026-12-18"],
                "weather_code": [2, 61, 81, 0, 3, 1],
                "temperature_2m_max": [26.9, 27.7, 27.3, 23.6, 23.1, 24.0],
                "temperature_2m_min": [23.0, 22.2, 18.8, 14.9, 20.3, 21.0],
                "precipitation_probability_max": [21, 55, 81, 5, 40, 10],
                "precipitation_sum": [0.0, 5.4, 12.2, 0.0, 1.1, 0.2],
                "uv_index_max": [4.6, 4.5, 2.6, 5.1, 3.1, 4.9],
                "sunrise": ["2026-12-13T06:58", "2026-12-14T06:59", "2026-12-15T06:59", "2026-12-16T07:00", "2026-12-17T07:00", "2026-12-18T07:01"],
                "sunset": ["2026-12-13T17:30", "2026-12-14T17:31", "2026-12-15T17:31", "2026-12-16T07:32", "2026-12-17T17:32", "2026-12-18T17:33"],
                "wind_speed_10m_max": [12.4, 15.8, 18.2, 9.5, 11.0, 10.2],
                "wind_direction_10m_dominant": [135, 180, 350, 25, 90, 60]
              }
            }
            """;

    @Test
    void parseOpenMeteoResponse_mapsCurrentHourlyAndFiveDayForecast() throws Exception {
        WeatherForecastService service = new WeatherForecastService(
                restTemplate, new ObjectMapper(), 26.0112, -80.1495, "America/New_York", "https://api.open-meteo.com/v1/forecast");

        LocalDateTime fetchedUtc = LocalDateTime.of(2026, 12, 14, 3, 30);
        var snap = service.parseOpenMeteoResponse(SAMPLE_OPEN_METEO_JSON, fetchedUtc, ZoneId.of("America/New_York"));

        assertThat(snap, is(notNullValue()));
        assertThat(snap.current().tempC(), is(24.6));
        assertThat(snap.current().feelsLikeC(), is(25.1));
        assertThat(snap.current().condition(), is("Partly Cloudy"));
        assertThat(snap.current().icon(), is("partly-night"));
        assertThat(snap.current().todayIcon(), is("partly"));
        assertThat(snap.current().windDir(), is("SE"));
        assertThat(snap.current().windDirDeg(), is(135.0));
        assertThat(snap.current().ahGm3(), is(18.5));
        assertThat(snap.current().uvMax(), is(4.6));
        assertThat(snap.current().sunrise(), is("6:58 AM"));
        assertThat(snap.current().sunset(), is("5:30 PM"));

        assertThat(snap.hourly(), hasSize(6));
        assertThat(snap.hourly().get(0).label(), is("Now"));
        assertThat(snap.hourly().get(0).tempC(), is(24.6));
        assertThat(snap.hourly().get(1).label(), is("1a"));
        assertThat(snap.hourly().get(2).label(), is("4a"));
        assertThat(snap.hourly().get(2).icon(), is("rain"));

        assertThat(snap.daily(), hasSize(6));
        assertThat(snap.daily().get(0).dayLabel(), is("Today"));
        assertThat(snap.daily().get(0).ahGm3(), is(18.5));
        assertThat(snap.daily().get(0).windMph(), is(12.4));
        assertThat(snap.daily().get(0).windDirDeg(), is(135.0));
        assertThat(snap.daily().get(1).dayLabel(), is("Mon 14"));
        assertThat(snap.daily().get(1).fullDayLabel(), is("Monday, Dec 14"));
        assertThat(snap.daily().get(1).precipMm(), is(5.4));
        assertThat(snap.daily().get(1).uvMax(), is(4.5));
        assertThat(snap.daily().get(1).sunrise(), is("6:59 AM"));
        assertThat(snap.daily().get(1).sunset(), is("5:31 PM"));
        assertThat(snap.daily().get(1).hourly(), hasSize(3)); // 6a, 9a, 12p present in sample
        assertThat(snap.daily().get(1).hourly().get(0).label(), is("6a"));
        assertThat(snap.daily().get(1).ahGm3(), is(notNullValue()));
        assertThat(snap.daily().get(2).rainProb(), is(81));
        assertThat(snap.daily().get(2).precipMm(), is(12.2));
        assertThat(snap.daily().get(3).icon(), is("sun"));
        assertThat(snap.daily().get(5).dayLabel(), is("Fri 18"));
    }

    @Test
    void refreshForecast_cachesParsedSnapshotAndKeepsCacheOnError() {
        when(restTemplate.getForObject(any(URI.class), eq(String.class)))
                .thenReturn(SAMPLE_OPEN_METEO_JSON)
                .thenThrow(new RuntimeException("network timeout"));

        WeatherForecastService service = new WeatherForecastService(
                restTemplate, new ObjectMapper(), 26.0112, -80.1495, "America/New_York", "https://api.open-meteo.com/v1/forecast");

        assertThat(service.buildUri().toString(), containsString("timezone=America/New_York"));
        assertThat(service.buildUri().toString(), containsString("forecast_days=16"));
        assertThat(service.buildUri().toString(), containsString("wind_direction_10m_dominant"));
        assertThat(service.buildUri().toString(), containsString("relative_humidity_2m"));
        assertThat(service.buildUri().toString(), not(containsString("%252F")));

        service.refreshForecast();
        assertThat(service.getLatestForecast().isPresent(), is(true));
        assertThat(service.getLatestForecast().get().current().condition(), is("Partly Cloudy"));

        // Second refresh fails -> previously cached snapshot stays intact
        service.refreshForecast();
        assertThat(service.getLatestForecast().isPresent(), is(true));
    }

    @Test
    void searchLocations_parsesOpenMeteoGeocodingAndCachesByQuery() {
        String geoJson = """
                {
                  "results": [
                    {
                      "name": "Bolzano",
                      "admin1": "Trentino-South Tyrol",
                      "country": "Italy",
                      "country_code": "it",
                      "latitude": 46.4983,
                      "longitude": 11.3548,
                      "timezone": "Europe/Rome"
                    }
                  ]
                }
                """;
        when(restTemplate.getForObject(any(URI.class), eq(String.class))).thenReturn(geoJson);

        WeatherForecastService service = new WeatherForecastService(
                restTemplate, new ObjectMapper(), 26.0112, -80.1495, "America/New_York", "https://api.open-meteo.com/v1/forecast");

        assertThat(service.searchLocations("a"), is(empty()));

        var first = service.searchLocations("Bolz");
        assertThat(first, hasSize(1));
        assertThat(first.get(0).name(), is("Bolzano"));
        assertThat(first.get(0).displayName(), is("Bolzano, IT"));
        assertThat(first.get(0).timezone(), is("Europe/Rome"));

        // Second lookup for same query (case-insensitive) hits cache
        var second = service.searchLocations("bolz");
        assertThat(second, hasSize(1));
        verify(restTemplate, times(1)).getForObject(any(URI.class), eq(String.class));
    }

    @Test
    void getForecastForLocation_fetchesRemoteCoordinatesCachesAndValidatesBounds() {
        when(restTemplate.getForObject(any(URI.class), eq(String.class))).thenReturn(SAMPLE_OPEN_METEO_JSON);

        WeatherForecastService service = new WeatherForecastService(
                restTemplate, new ObjectMapper(), 26.0112, -80.1495, "America/New_York", "https://api.open-meteo.com/v1/forecast");

        assertThat(service.getForecastForLocation(95.0, 10.0, "UTC", "Invalid").isEmpty(), is(true));

        var first = service.getForecastForLocation(46.4983, 11.3548, "Europe/Rome", "Bolzano, IT");
        assertThat(first.isPresent(), is(true));
        assertThat(first.get().locationName(), is("Bolzano, IT"));
        assertThat(first.get().localTime(), is(notNullValue()));
        assertThat(first.get().daily(), hasSize(6));

        // Second call within TTL hits remote cache
        var cached = service.getForecastForLocation(46.4983, 11.3548, "Europe/Rome", "Bolzano, IT");
        assertThat(cached.isPresent(), is(true));
        verify(restTemplate, times(1)).getForObject(any(URI.class), eq(String.class));
    }

    @Test
    void getRemoteChartSeries_requestsPastDaysAndSplitsPastAndFutureWithComputedAh() {
        String chartJson = """
                {
                  "timezone": "Europe/Rome",
                  "hourly": {
                    "time": [
                      "2026-12-18T12:00",
                      "2026-12-19T12:00",
                      "2026-12-20T12:00",
                      "2026-12-21T12:00"
                    ],
                    "temperature_2m": [4.0, 6.0, 8.0, 10.0],
                    "relative_humidity_2m": [80, 70, 60, 50],
                    "wind_speed_10m": [8.5, 12.0, 15.5, 9.0],
                    "precipitation": [0.0, 1.4, 3.2, 0.0]
                  }
                }
                """;
        when(restTemplate.getForObject(any(URI.class), eq(String.class))).thenReturn(chartJson);

        WeatherForecastService service = new WeatherForecastService(
                restTemplate, new ObjectMapper(), 26.0112, -80.1495, "America/New_York", "https://api.open-meteo.com/v1/forecast");

        URI uri = service.buildChartUri(46.4983, 11.3548, "Europe/Rome", 7);
        assertThat(uri.toString().contains("past_days=7"), is(true));
        assertThat(uri.toString().contains("forecast_days=16"), is(true));
        assertThat(uri.toString().contains("wind_speed_10m"), is(true));
        assertThat(uri.toString().contains("precipitation"), is(true));
        assertThat(uri.toString().contains("wind_speed_unit=mph"), is(true));

        LocalDateTime nowUtc = LocalDateTime.of(2026, 12, 19, 18, 0);
        var res = service.getRemoteChartSeries(46.4983, 11.3548, "Europe/Rome", "Bolzano, IT", java.time.Duration.ofDays(2), 5, nowUtc);
        assertThat(res.isPresent(), is(true));
        assertThat(res.get().locationName(), is("Bolzano, IT"));
        assertThat(res.get().timezone(), is("Europe/Rome"));
        assertThat(res.get().nowLabel(), is("7:00 PM"));
        assertThat(res.get().past(), hasSize(2));
        assertThat(res.get().future(), hasSize(2));
        assertThat(res.get().past().get(0).ahGm3(), is(notNullValue()));
        assertThat(res.get().past().get(1).windMph(), is(12.0));
        assertThat(res.get().past().get(1).precipMm(), is(1.4));
        assertThat(res.get().future().get(0).ahGm3(), is(notNullValue()));
        assertThat(res.get().future().get(0).windMph(), is(15.5));
        assertThat(res.get().future().get(0).precipMm(), is(3.2));
    }
}
