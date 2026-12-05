package dev.locus.core.agent.calc

import dev.locus.core.agent.calc.Dimension.AREA
import dev.locus.core.agent.calc.Dimension.DATA
import dev.locus.core.agent.calc.Dimension.LENGTH
import dev.locus.core.agent.calc.Dimension.MASS
import dev.locus.core.agent.calc.Dimension.SPEED
import dev.locus.core.agent.calc.Dimension.TEMPERATURE
import dev.locus.core.agent.calc.Dimension.TIME
import dev.locus.core.agent.calc.Dimension.VOLUME

/**
 * The units calculate knows, by exact definition (NIST Handbook 44 appendix C and SP 811; IEC 80000-13
 * for binary prefixes). Factors are strings, so each is the exact decimal written here.
 */
internal object UnitTable {
    fun fill(b: UnitBuilder) {
        b.length()
        b.mass()
        b.volume()
        b.area()
        b.speed()
        b.data()
        b.time()
        b.temperature()
    }

    private fun UnitBuilder.length() {
        add(LENGTH, "nm", "nanometres", "0.000000001", "nanometer", "nanometers", "nanometre")
        add(LENGTH, "µm", "micrometres", "0.000001", "um", "micrometer", "micrometers", "micrometre", "micron", "microns")
        add(LENGTH, "mm", "millimetres", "0.001", "millimeter", "millimeters", "millimetre")
        add(LENGTH, "cm", "centimetres", "0.01", "centimeter", "centimeters", "centimetre")
        add(LENGTH, "m", "metres", "1", "meter", "meters", "metre")
        add(LENGTH, "km", "kilometres", "1000", "kilometer", "kilometers", "kilometre", "kms")
        add(LENGTH, "in", "inches", "0.0254", "inch", "\"", "″")
        add(LENGTH, "ft", "feet", "0.3048", "foot", "'", "′")
        add(LENGTH, "yd", "yards", "0.9144", "yard", "yds")
        add(LENGTH, "mi", "miles", "1609.344", "mile")
        add(LENGTH, "nmi", "nautical miles", "1852", "nautical mile", exact = listOf("NM"))
    }

    private fun UnitBuilder.mass() {
        add(MASS, "µg", "micrograms", "0.000000001", "ug", "mcg", "microgram")
        add(MASS, "mg", "milligrams", "0.000001", "milligram")
        add(MASS, "g", "grams", "0.001", "gram")
        add(MASS, "kg", "kilograms", "1", "kilogram", "kilo", "kilos", "kgs")
        add(MASS, "t", "tonnes", "1000", "tonne", "metric ton", "metric tons")
        add(MASS, "oz", "ounces", "0.028349523125", "ounce")
        add(MASS, "lb", "pounds", "0.45359237", "pound", "lbs")
        add(MASS, "st", "stone", "6.35029318", "stones")
        add(MASS, "short ton", "short tons", "907.18474", "us ton", "us tons")
        add(MASS, "long ton", "long tons", "1016.0469088", "imperial ton", "imperial tons", "uk ton", "uk tons")
    }

    private fun UnitBuilder.volume() {
        val us = "US customary units."
        add(VOLUME, "mL", "millilitres", "0.001", "ml", "milliliter", "milliliters", "millilitre", "cm³", "cm3", "cc")
        add(VOLUME, "cL", "centilitres", "0.01", "cl", "centiliter", "centiliters", "centilitre")
        add(VOLUME, "dL", "decilitres", "0.1", "dl", "deciliter", "deciliters", "decilitre")
        add(VOLUME, "L", "litres", "1", "l", "liter", "liters", "litre", "dm³", "dm3")
        add(VOLUME, "m³", "cubic metres", "1000", "m3", "cubic meter", "cubic meters", "cubic metre")
        add(VOLUME, "ft³", "cubic feet", "28.316846592", "ft3", "cu ft", "cubic foot")
        add(VOLUME, "in³", "cubic inches", "0.016387064", "in3", "cu in", "cubic inch")
        add(VOLUME, "gal", "US gallons", "3.785411784", "gallon", "gallons", "us gallon", "us gallons", "us gal", note = "A gallon is the US gallon (3.785411784 L); write imperial gallon for the UK one.")
        add(VOLUME, "qt", "US quarts", "0.946352946", "quart", "quarts", "us quart", "us quarts", note = us)
        add(VOLUME, "pt", "US pints", "0.473176473", "pint", "pints", "us pint", "us pints", note = "A pint is the US pint (473.176473 mL); write imperial pint for the UK one.")
        add(VOLUME, "cup", "US cups", "0.2365882365", "cups", "us cup", "us cups", note = us)
        add(VOLUME, "fl oz", "US fluid ounces", "0.0295735295625", "floz", "fluid ounce", "fluid ounces", "us fl oz", note = "A fluid ounce is the US one (29.5735295625 mL); write uk fl oz for the imperial one.")
        add(VOLUME, "tbsp", "US tablespoons", "0.01478676478125", "tablespoon", "tablespoons", note = us)
        add(VOLUME, "tsp", "US teaspoons", "0.00492892159375", "teaspoon", "teaspoons", note = us)
        add(VOLUME, "imp gal", "imperial gallons", "4.54609", "imperial gallon", "uk gallon", "uk gallons")
        add(VOLUME, "imp pt", "imperial pints", "0.56826125", "imperial pint", "uk pint", "uk pints")
        add(VOLUME, "imp fl oz", "imperial fluid ounces", "0.0284130625", "imperial fluid ounce", "uk fl oz", "uk fluid ounce", "uk fluid ounces")
    }

    private fun UnitBuilder.area() {
        add(AREA, "mm²", "square millimetres", "0.000001", "mm2", "sq mm", "square millimeter", "square millimeters")
        add(AREA, "cm²", "square centimetres", "0.0001", "cm2", "sq cm", "square centimeter", "square centimeters")
        add(AREA, "m²", "square metres", "1", "m2", "sq m", "sqm", "square meter", "square meters", "square metre")
        add(AREA, "km²", "square kilometres", "1000000", "km2", "sq km", "square kilometer", "square kilometers", "square kilometre")
        add(AREA, "ha", "hectares", "10000", "hectare")
        add(AREA, "in²", "square inches", "0.00064516", "in2", "sq in", "square inch")
        add(AREA, "ft²", "square feet", "0.09290304", "ft2", "sq ft", "sqft", "square foot")
        add(AREA, "yd²", "square yards", "0.83612736", "yd2", "sq yd", "square yard")
        add(AREA, "ac", "acres", "4046.8564224", "acre")
        add(AREA, "mi²", "square miles", "2589988.110336", "mi2", "sq mi", "square mile")
    }

    private fun UnitBuilder.speed() {
        add(SPEED, "m/s", "metres per second", "1", "mps", "meters per second", "meter per second", "metre per second")
        add(SPEED, "km/h", "kilometres per hour", "1000", "kph", "kmh", "km/hr", "kmph", "kilometers per hour", "kilometer per hour", den = "3600")
        add(SPEED, "mph", "miles per hour", "1609.344", "mi/h", "mile per hour", den = "3600")
        add(SPEED, "kn", "knots", "1852", "knot", "kt", "kts", den = "3600")
        add(SPEED, "ft/s", "feet per second", "0.3048", "fps", "foot per second")
    }

    private fun UnitBuilder.data() {
        val bytes = "Lower-case kb, mb, gb and tb are read as bytes; write Kb, Mb, Gb or Tb (or kbit, Mbit…) for bits."
        add(DATA, "bit", "bits", "1", "bits")
        add(DATA, "B", "bytes", "8", "byte", "bytes", symbolExact = true)
        add(DATA, "kB", "kilobytes", "8000", "kilobyte", "kilobytes", exact = listOf("KB"), symbolExact = true)
        add(DATA, "MB", "megabytes", "8000000", "megabyte", "megabytes", symbolExact = true)
        add(DATA, "GB", "gigabytes", "8000000000", "gigabyte", "gigabytes", symbolExact = true)
        add(DATA, "TB", "terabytes", "8000000000000", "terabyte", "terabytes", symbolExact = true)
        add(DATA, "PB", "petabytes", "8000000000000000", "petabyte", "petabytes", symbolExact = true)
        add(DATA, "KiB", "kibibytes", "8192", "kibibyte", "kibibytes")
        add(DATA, "MiB", "mebibytes", "8388608", "mebibyte", "mebibytes")
        add(DATA, "GiB", "gibibytes", "8589934592", "gibibyte", "gibibytes")
        add(DATA, "TiB", "tebibytes", "8796093022208", "tebibyte", "tebibytes")
        add(DATA, "PiB", "pebibytes", "9007199254740992", "pebibyte", "pebibytes")
        add(DATA, "kbit", "kilobits", "1000", "kilobit", "kilobits", "kbits", exact = listOf("Kb"))
        add(DATA, "Mbit", "megabits", "1000000", "megabit", "megabits", "mbits", exact = listOf("Mb"))
        add(DATA, "Gbit", "gigabits", "1000000000", "gigabit", "gigabits", "gbits", exact = listOf("Gb"))
        add(DATA, "Tbit", "terabits", "1000000000000", "terabit", "terabits", "tbits", exact = listOf("Tb"))
        // Lower case, as people often type it: read as bytes, and the reply says so. The exact-case
        // symbols above (kB, KB, Kb, MB, Mb…) are matched before these.
        add(DATA, "kB", "kilobytes", "8000", note = bytes)
        add(DATA, "MB", "megabytes", "8000000", note = bytes)
        add(DATA, "GB", "gigabytes", "8000000000", note = bytes)
        add(DATA, "TB", "terabytes", "8000000000000", note = bytes)
    }

    private fun UnitBuilder.time() {
        val average = "A month is 1/12 of an average Gregorian year (30.436875 days) and a year 365.2425 days."
        add(TIME, "ns", "nanoseconds", "0.000000001", "nanosecond")
        add(TIME, "µs", "microseconds", "0.000001", "us", "microsecond")
        add(TIME, "ms", "milliseconds", "0.001", "millisecond", "msec")
        add(TIME, "s", "seconds", "1", "sec", "secs", "second")
        add(TIME, "min", "minutes", "60", "mins", "minute")
        add(TIME, "h", "hours", "3600", "hr", "hrs", "hour")
        add(TIME, "d", "days", "86400", "day")
        add(TIME, "wk", "weeks", "604800", "week", "wks")
        add(TIME, "mo", "months", "2629746", "month", note = average)
        add(TIME, "yr", "years", "31556952", "year", "yrs", note = average)
    }

    private fun UnitBuilder.temperature() {
        add(TEMPERATURE, "°C", "degrees Celsius", "1", "c", "celsius", "degc", "deg c", "degrees c", "degree celsius", offset = "273.15")
        add(TEMPERATURE, "°F", "degrees Fahrenheit", "5", "f", "fahrenheit", "degf", "deg f", "degrees f", "degree fahrenheit", den = "9", offset = "459.67")
        add(TEMPERATURE, "K", "kelvin", "1", "kelvins")
    }
}
