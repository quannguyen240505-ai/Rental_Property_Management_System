package com.rental.property.service;

import java.math.BigDecimal;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import com.rental.property.dto.request.RoomSearchRequest;
import com.rental.property.repository.RoomRepository.SearchLocation;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static com.rental.property.service.RoomAmenities.Feature.*;
import static com.rental.property.service.RoomAmenities.State.*;
import static org.assertj.core.api.Assertions.assertThat;

class RoomQueryParserTest {
    private static final UUID SEA = UUID.fromString("10000000-0000-4000-8000-000000000001");
    private static final UUID PARK = UUID.fromString("10000000-0000-4000-8000-000000000002");
    private static final UUID HILL = UUID.fromString("10000000-0000-4000-8000-000000000003");
    private static final List<SearchLocation> LOCATIONS = List.of(
            location(SEA, "Khu Hải Âu", "29 Đường An Dương Vương, Quy Nhơn"),
            location(PARK, "Khu Ban Mai", "Đường Tây Sơn, Quy Nhơn"),
            location(HILL, "Khu Hoa Nắng", "Đường Nguyễn Tri Phương, Thành phố Hồ Chí Minh"));

    private RoomQueryParser.Plan parse(String query) {
        return parse(query, null, null, null);
    }

    private RoomQueryParser.Plan parse(String query, UUID property, String rent, String area) {
        var req = RoomSearchRequest.parse(query, property == null ? null : property.toString(), rent, area, null, null, null);
        return RoomQueryParser.parse(req, () -> LOCATIONS);
    }

    @ParameterizedTest
    @CsvSource(value = {"dưới 2 triệu|1999999", "không quá 2 triệu|2000000", "toi da 2tr|2000000",
            "dưới 2 củ|1999999", "dưới 2.500.000đ|2499999", "tối đa 2tr7|2700000",
            "không vượt quá 2,3 triệu|2300000", "trần giá 2,3 triệu|2300000"}, delimiter = '|')
    void normalizesPriceWithoutWideningStrictBounds(String text, long rent) {
        var plan = parse(text);
        assertThat(plan.maxRent()).isEqualTo(rent);
        assertThat(plan.browse()).isTrue();
        assertThat(plan.blocked()).isFalse();
    }

    @ParameterizedTest
    @CsvSource(value = {"diện tích trên 25m²|25.01", "từ 25m2|25.00", "ít nhất 20m²|20.00",
            "trên 25,015m2|25.02", "từ 25,015m2|25.02"}, delimiter = '|')
    void usesAreaColumnPrecisionAndConservesStrictness(String text, String area) {
        var plan = parse(text);
        assertThat(plan.minArea()).isEqualByComparingTo(area);
        assertThat(plan.browse()).isTrue();
    }

    @Test void preferenceAndUnsupportedFragmentsNeverBecomeUnfilteredBrowse() {
        assertThat(parse("khoảng 2 triệu").maxRent()).isNull();
        assertThat(parse("khoảng 2 triệu").browse()).isFalse();
        assertThat(parse("ưu tiên dưới 2 triệu").maxRent()).isNull();
        assertThat(parse("ưu tiên giá thuê tối đa 2 triệu").maxRent()).isNull();
        assertThat(parse("ưu tiên phòng rộng từ 30 m²").minArea()).isNull();
        var mixed = parse("dưới 2 triệu, ưu tiên phòng rộng từ 30 m²");
        assertThat(mixed.maxRent()).isEqualTo(1_999_999L);
        assertThat(mixed.minArea()).isNull();
        assertThat(parse("dưới 2 triệu, đi bộ tới trường").browse()).isFalse();
        assertThat(parse("phòng ở nơi có ban công").browse()).isFalse();
        assertThat(parse("phòng có hồ dưới 2 triệu").browse()).isFalse();
        assertThat(parse("studio dưới 2 triệu").browse()).isFalse();
    }

    @Test void intersectsLocationPriceAndAreaWithExplicitFilters() {
        var plan = parse("phong o Quy Nhon gia khong qua 2tr tu 25m2", PARK, "1900000", "28.50");
        assertThat(plan.propertyIds()).containsExactly(PARK);
        assertThat(plan.maxRent()).isEqualTo(1_900_000L);
        assertThat(plan.minArea()).isEqualByComparingTo("28.50");
        assertThat(plan.browse()).isTrue();
        assertThat(parse("phòng ở Quy Nhơn").propertyIds()).isEqualTo(Set.of(SEA, PARK));
        assertThat(parse("phòng ở khu Hai Au").propertyIds()).containsExactly(SEA);
        assertThat(parse("phòng ở đường Tây Sơn").propertyIds()).containsExactly(PARK);
        assertThat(parse("phòng gần Khu Hải Âu").propertyIds()).isEmpty();
        assertThat(parse("phòng ở Khu Hải Âu", HILL, null, null).blocked()).isTrue();
        assertThat(parse("phòng ở Khu Hải Âu và Khu Ban Mai").blocked()).isTrue();
        assertThat(parse("dưới 0đ").blocked()).isTrue();
    }

    @Test void understandsCodeAndCommonMandatoryAmenities() {
        var code = parse("A201");
        assertThat(code.request().query()).isEqualTo("A201");
        assertThat(code.blocked()).isFalse();
        assertThat(code.browse()).isFalse();
        var query = parse("phong co dieu hoa va cho nau an, WC rieng, duoi 2 trieu, tu 20m2");
        assertThat(query.maxRent()).isEqualTo(1_999_999L);
        assertThat(query.minArea()).isEqualByComparingTo("20");
        assertThat(query.amenities().values()).containsEntry(AC, PRESENT).containsEntry(KITCHEN, PRESENT)
                .containsEntry(PRIVATE_WC, PRESENT);
        assertThat(query.amenities().accepts("Có máy lạnh và bếp", "Nhà vệ sinh riêng")).isTrue();
        assertThat(query.amenities().accepts("Không có máy lạnh", "Bếp mini, WC riêng")).isFalse();
    }

    @Test void requiresExplicitAbsenceAndKeepsPreferencesSoft() {
        var absent = parse("phòng không có máy lạnh").amenities();
        assertThat(absent.values()).containsEntry(AC, ABSENT);
        assertThat(absent.accepts("Phòng có quạt", "Không lắp điều hòa. Cửa sổ rộng.")).isTrue();
        assertThat(absent.accepts("Phòng có quạt", "Cửa sổ rộng.")).isFalse();
        assertThat(absent.accepts("Phòng có máy lạnh", "Không có điều hòa.")).isFalse();
        assertThat(parse("không cần máy lạnh").amenities().values()).isEmpty();
        assertThat(parse("mẹ không dùng máy lạnh nên phòng không lắp máy lạnh").amenities().values())
                .containsEntry(AC, ABSENT);
        assertThat(parse("ưu tiên không có máy lạnh").amenities().values()).isEmpty();
        assertThat(parse("không cần phải có máy lạnh").amenities().values()).isEmpty();
        assertThat(parse("ưu tiên máy lạnh").amenities().values()).isEmpty();
        assertThat(parse("có bếp, nếu có máy lạnh thì tốt").amenities().values()).containsOnlyKeys(KITCHEN);
        assertThat(parse("phòng có máy lạnh nhưng không có điều hòa").blocked()).isTrue();
    }

    @Test void recognizesAllInventoryFeaturesAndAvoidsProximityOrSpeculation() {
        var required = parse("phòng có ban công, cửa sổ, nội thất, gác lửng, chỗ để xe và hồ bơi").amenities();
        assertThat(required.values()).containsOnlyKeys(BALCONY, WINDOW, FURNITURE, LOFT, PARKING, POOL);
        assertThat(required.accepts("Ban công, cửa sổ, có nội thất", "Gác lửng, chỗ giữ xe. Có bể bơi.")).isTrue();
        var pool = parse("phòng có hồ bơi").amenities();
        assertThat(pool.accepts("Studio gần hồ bơi", "Có cửa sổ nhìn ra hồ bơi công cộng.")).isFalse();
        assertThat(pool.accepts("Phòng có gác", "Hồ bơi cách 300 m.")).isFalse();
        assertThat(pool.accepts("Phòng có gác", "Có thể xây hồ bơi.")).isFalse();
        var parking = parse("phòng có chỗ để xe").amenities();
        assertThat(parking.accepts("Phòng có gác", "Có chỗ xe máy và quạt.")).isTrue();
        assertThat(parking.accepts("Phòng có gác", "Có Wi-Fi, giữ xe máy.")).isTrue();
        assertThat(parking.accepts("Phòng có gác", "Gần bãi giữ xe máy.")).isFalse();
        var ac = parse("phòng có điều hòa").amenities();
        assertThat(ac.accepts("Studio", "Phòng có thể lắp máy lạnh theo yêu cầu.")).isFalse();
        assertThat(ac.accepts("Studio", "Không có ban công\nMáy lạnh, WC riêng")).isTrue();
        var privateWc = parse("phòng có WC riêng").amenities();
        assertThat(privateWc.accepts("Studio", "WC dùng chung")).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {"cách làm hộ chiếu", "cach lam ho chieu o Ho Chi Minh", "huong dan xin visa",
            "asdf qwerty zxcv", "zzzz qrxst", "???"})
    void rejectsClearOutOfScopeOrNoiseBeforeRetrieval(String query) {
        assertThat(parse(query).blocked()).isTrue();
    }

    @Test void preservesRentalContextEvenWithAnUnrelatedLandmark() {
        assertThat(parse("tôi cần phòng gần nơi làm hộ chiếu").blocked()).isFalse();
        assertThat(parse("xin chào bạn").browse()).isFalse();
    }

    private static SearchLocation location(UUID id, String name, String address) {
        return new SearchLocation() {
            public UUID getId() { return id; }
            public String getName() { return name; }
            public String getAddress() { return address; }
        };
    }
}
