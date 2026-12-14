package com.rental.property.dto;

/** JPEG data URL only; the server validates, strips metadata and bounds image size. */
public record GalleryPhoto(String kind, String src) { }
