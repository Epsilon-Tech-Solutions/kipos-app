package com.kipos.shared.kra

import com.kipos.shared.model.KraCodeItem

/**
 * Local fallback KRA eTIMS code lists seeded on database initialization and refreshed
 * from `GET /api/v1/codes` (which proxies KRA `selectCodeList` / `selectItemClsList`).
 */
object KraDefaultCodeLists {
    const val GROUP_UNIT = "UNIT"
    const val GROUP_PACKAGING = "PACKAGING"
    const val GROUP_TAX_TYPE = "TAX_TYPE"
    const val GROUP_ITEM_TYPE = "ITEM_TYPE"
    const val GROUP_ORIGIN_COUNTRY = "ORIGIN_COUNTRY"
    const val GROUP_ITEM_CLASS = "ITEM_CLASS"

    val ALL_GROUPS: List<String> = listOf(
        GROUP_UNIT,
        GROUP_PACKAGING,
        GROUP_TAX_TYPE,
        GROUP_ITEM_TYPE,
        GROUP_ORIGIN_COUNTRY,
        GROUP_ITEM_CLASS,
    )

    val DEFAULT_UNITS: List<KraCodeItem> = listOf(
        KraCodeItem(GROUP_UNIT, "U", "Each / Unit", "Single piece or unit", 1),
        KraCodeItem(GROUP_UNIT, "KG", "Kilogram", "Weight in kilograms", 2),
        KraCodeItem(GROUP_UNIT, "G", "Gram", "Weight in grams", 3),
        KraCodeItem(GROUP_UNIT, "LTR", "Litre", "Liquid volume in litres", 4),
        KraCodeItem(GROUP_UNIT, "ML", "Millilitre", "Liquid volume in millilitres", 5),
        KraCodeItem(GROUP_UNIT, "PK", "Packet", "Retail packet", 6),
        KraCodeItem(GROUP_UNIT, "BX", "Box", "Box", 7),
        KraCodeItem(GROUP_UNIT, "DZ", "Dozen", "Twelve units", 8),
        KraCodeItem(GROUP_UNIT, "MTR", "Metre", "Length in metres", 9),
    )

    val DEFAULT_PACKAGING: List<KraCodeItem> = listOf(
        KraCodeItem(GROUP_PACKAGING, "NT", "Net / Loose", "Unpackaged or net quantity", 1),
        KraCodeItem(GROUP_PACKAGING, "CT", "Carton", "Carton packaging", 2),
        KraCodeItem(GROUP_PACKAGING, "BG", "Bag", "Bag or sack", 3),
        KraCodeItem(GROUP_PACKAGING, "BA", "Barrel / Drum", "Barrel or drum", 4),
        KraCodeItem(GROUP_PACKAGING, "BO", "Bottle", "Bottle", 5),
        KraCodeItem(GROUP_PACKAGING, "CN", "Can / Tin", "Can or tin", 6),
        KraCodeItem(GROUP_PACKAGING, "PK", "Packet / Pouch", "Packet or pouch", 7),
        KraCodeItem(GROUP_PACKAGING, "JR", "Jar", "Jar", 8),
    )

    val DEFAULT_TAX_TYPES: List<KraCodeItem> = listOf(
        KraCodeItem(GROUP_TAX_TYPE, "A", "Exempt (0%)", "VAT Exempt goods/services", 1),
        KraCodeItem(GROUP_TAX_TYPE, "B", "VAT Standard (16%)", "Standard 16% VAT", 2),
        KraCodeItem(GROUP_TAX_TYPE, "C", "Zero-Rated (0%)", "Zero-rated VAT supplies", 3),
        KraCodeItem(GROUP_TAX_TYPE, "D", "Non-VAT (0%)", "Out of scope / Non-VAT", 4),
        KraCodeItem(GROUP_TAX_TYPE, "E", "VAT Reduced (8%)", "Reduced 8% VAT rate", 5),
    )

    val DEFAULT_ITEM_TYPES: List<KraCodeItem> = listOf(
        KraCodeItem(GROUP_ITEM_TYPE, "1", "Raw Material", "Raw material for production", 1),
        KraCodeItem(GROUP_ITEM_TYPE, "2", "Finished Product", "Standard retail goods", 2),
        KraCodeItem(GROUP_ITEM_TYPE, "3", "Service", "Service item (no stock deduction)", 3),
    )

    val DEFAULT_ORIGIN_COUNTRIES: List<KraCodeItem> = listOf(
        KraCodeItem(GROUP_ORIGIN_COUNTRY, "KE", "Kenya", "Republic of Kenya", 1),
        KraCodeItem(GROUP_ORIGIN_COUNTRY, "UG", "Uganda", "Republic of Uganda", 2),
        KraCodeItem(GROUP_ORIGIN_COUNTRY, "TZ", "Tanzania", "United Republic of Tanzania", 3),
        KraCodeItem(GROUP_ORIGIN_COUNTRY, "RW", "Rwanda", "Republic of Rwanda", 4),
        KraCodeItem(GROUP_ORIGIN_COUNTRY, "CN", "China", "People's Republic of China", 5),
        KraCodeItem(GROUP_ORIGIN_COUNTRY, "IN", "India", "Republic of India", 6),
        KraCodeItem(GROUP_ORIGIN_COUNTRY, "AE", "United Arab Emirates", "United Arab Emirates", 7),
        KraCodeItem(GROUP_ORIGIN_COUNTRY, "GB", "United Kingdom", "United Kingdom", 8),
        KraCodeItem(GROUP_ORIGIN_COUNTRY, "US", "United States", "United States of America", 9),
    )

    val DEFAULT_ITEM_CLASSES: List<KraCodeItem> = listOf(
        KraCodeItem(GROUP_ITEM_CLASS, "50161509", "Sugars & Sweeteners", "Granulated sugar, jaggery", 1),
        KraCodeItem(GROUP_ITEM_CLASS, "50221100", "Cereals & Flour", "Maize flour, wheat flour, rice", 2),
        KraCodeItem(GROUP_ITEM_CLASS, "50131700", "Milk & Dairy", "Fresh milk, UHT milk, yoghurt", 3),
        KraCodeItem(GROUP_ITEM_CLASS, "50181900", "Bread & Bakery", "Loaf bread, buns, chapati", 4),
        KraCodeItem(GROUP_ITEM_CLASS, "50151500", "Cooking Oils & Fats", "Vegetable cooking oil, margarine", 5),
        KraCodeItem(GROUP_ITEM_CLASS, "50202300", "Non-Alcoholic Beverages", "Soda, bottled water, juice", 6),
        KraCodeItem(GROUP_ITEM_CLASS, "50201700", "Tea & Coffee", "Tea leaves, instant coffee", 7),
        KraCodeItem(GROUP_ITEM_CLASS, "50400000", "Fresh Vegetables", "Tomatoes, onions, sukuma wiki", 8),
        KraCodeItem(GROUP_ITEM_CLASS, "47131800", "Cleaning & Soaps", "Bar soap, washing powder, bleach", 9),
        KraCodeItem(GROUP_ITEM_CLASS, "53131600", "Personal Care", "Toothpaste, lotion, tissues", 10),
        KraCodeItem(GROUP_ITEM_CLASS, "81111800", "Airtime & Services", "Mobile airtime & retail services", 11),
    )

    val ALL_DEFAULTS: List<KraCodeItem> =
        DEFAULT_UNITS +
            DEFAULT_PACKAGING +
            DEFAULT_TAX_TYPES +
            DEFAULT_ITEM_TYPES +
            DEFAULT_ORIGIN_COUNTRIES +
            DEFAULT_ITEM_CLASSES

    fun forGroup(group: String): List<KraCodeItem> = when (group.uppercase()) {
        GROUP_UNIT -> DEFAULT_UNITS
        GROUP_PACKAGING -> DEFAULT_PACKAGING
        GROUP_TAX_TYPE -> DEFAULT_TAX_TYPES
        GROUP_ITEM_TYPE -> DEFAULT_ITEM_TYPES
        GROUP_ORIGIN_COUNTRY -> DEFAULT_ORIGIN_COUNTRIES
        GROUP_ITEM_CLASS -> DEFAULT_ITEM_CLASSES
        else -> emptyList()
    }
}
