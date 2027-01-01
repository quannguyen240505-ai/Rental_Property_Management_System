package com.rental.property.service;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;

import com.rental.property.dto.response.RoomSearchRow;
import com.rental.property.repository.RoomRepository;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.SliceImpl;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class RoomSearchSnapshotServiceTest {
    private final RoomRepository repository = mock(RoomRepository.class);
    private final RoomSearchSnapshotService snapshot = new RoomSearchSnapshotService(repository);

    @Test void exposesOnlyContractFieldsAndFiltersSensitiveText() {
        var id = UUID.randomUUID();
        var row = new RoomSearchRow(id, "A101", "Phòng có gác", """
                Có máy lạnh và WC riêng
                Khách thuê - Nguyễn A
                Giá thuê: 2 triệu
                Gửi tới person@example.test hoặc 090-111-2222.
                """, "Khu A", null);
        var page = PageRequest.of(0, RoomSearchCatalog.SCAN_BATCH);
        when(repository.scanSearchRooms(null, null, null, page)).thenReturn(new SliceImpl<>(List.of(row), page, false));
        var raw = new String(snapshot.snapshot(), StandardCharsets.UTF_8);
        assertThat(raw).doesNotContain("Nguyễn", "person@", "090", "triệu", "contactPhone");
        var room = JsonMapper.builder().build().readTree(raw).path("rooms").get(0);
        assertThat(room.size()).isEqualTo(6);
        assertThat(room.path("roomId").asString()).isEqualTo(id.toString());
        assertThat(room.path("description").asString()).contains("Có máy lạnh");
        assertThat(room.get("address").isNull()).isTrue();
    }

    @Test void refusesCountsOverSnapshotLimitWithoutReadingPartialRows() {
        when(repository.countSearchRooms(null, null, null)).thenReturn(5001L);
        assertThatThrownBy(snapshot::snapshot).hasMessage("ROOM_SNAPSHOT_LIMIT_EXCEEDED");
        verify(repository).countSearchRooms(null, null, null);
        verifyNoMoreInteractions(repository);
    }

    @Test void refusesEncodedResponseOverEightMiB() {
        var text = "ấ".repeat(4096);
        when(repository.countSearchRooms(null, null, null)).thenReturn(800L);
        when(repository.scanSearchRooms(isNull(), isNull(), isNull(), any())).thenAnswer(call -> {
            PageRequest page = call.getArgument(3);
            var rows = java.util.stream.IntStream.range(0, 128)
                    .mapToObj(i -> new RoomSearchRow(UUID.randomUUID(), "A", "Phòng", text, "Khu", null)).toList();
            return new SliceImpl<>(rows, page, true);
        });
        assertThatThrownBy(snapshot::snapshot).hasMessage("ROOM_SNAPSHOT_LIMIT_EXCEEDED");
    }
}
