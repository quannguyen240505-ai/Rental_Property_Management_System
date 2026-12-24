
package com.rental.rental.dto;

public record CertifyOccupancyRequest(
        boolean confirmed,
        String certificationNote
) {
}
