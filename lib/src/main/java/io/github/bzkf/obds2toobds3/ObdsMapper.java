/*
 * This file is part of obds2-to-obds3
 *
 * Copyright (c) 2024 the original author or authors.
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy
 * of this software and associated documentation files (the "Software"), to deal
 * in the Software without restriction, including without limitation the rights
 * to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
 * copies of the Software, and to permit persons to whom the Software is
 * furnished to do so, subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in all
 * copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 * FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
 * AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 * LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
 * SOFTWARE.
 */

package io.github.bzkf.obds2toobds3;

import com.fasterxml.jackson.annotation.JsonInclude;
import de.basisdatensatz.obds.v2.ADTGEKID;
import de.basisdatensatz.obds.v3.OBDS;
import java.text.SimpleDateFormat;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.TimeZone;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.MapperFeature;
import tools.jackson.databind.SerializationFeature;
import tools.jackson.dataformat.xml.XmlMapper;
import tools.jackson.module.jakarta.xmlbind.JakartaXmlBindAnnotationModule;

public class ObdsMapper {

  public static final XmlMapper XML_MAPPER =
      XmlMapper.builder()
          .defaultUseWrapper(false)
          .defaultDateFormat(utcDateFormat())
          .defaultTimeZone(TimeZone.getTimeZone("UTC"))
          .addModule(new JakartaXmlBindAnnotationModule())
          .addModule(new PlainDateModule())
          .disable(MapperFeature.SORT_PROPERTIES_ALPHABETICALLY)
          .enable(SerializationFeature.INDENT_OUTPUT)
          // Morphologie_ICD_O and Morphologie_ICD_O_4 may alternate. Without merging, each new run
          // of
          // an element would replace the values read before.
          .withConfigOverride(List.class, override -> override.setMergeable(true))
          .changeDefaultPropertyInclusion(
              incl -> incl.withValueInclusion(JsonInclude.Include.NON_EMPTY))
          .build();

  /**
   * oBDS dates are plain calendar dates. Parsing and writing them in a fixed time zone keeps the
   * result independent of the JVM's default time zone.
   */
  private static SimpleDateFormat utcDateFormat() {
    var format = new SimpleDateFormat("yyyy-MM-dd");
    format.setTimeZone(TimeZone.getTimeZone("UTC"));
    return format;
  }

  private final PatientMapper patientMapper;

  private final boolean ignoreUnmappable;
  private final boolean disableSchemaValidation;

  private ObdsMapper(
      boolean ignoreUnmappable, boolean fixMissingId, boolean disableSchemaValidation) {
    this.ignoreUnmappable = ignoreUnmappable;
    this.disableSchemaValidation = disableSchemaValidation;
    patientMapper = new PatientMapper(ignoreUnmappable, fixMissingId);
  }

  public static Builder builder() {
    return new Builder();
  }

  public OBDS map(ADTGEKID adtgekid) {
    if (null == adtgekid) {
      throw new IllegalArgumentException("ADT_GEKID source cannot be null");
    }

    // In oBDS v2 sind diese Elemente optional, in oBDS v3 werden sie jedoch benötigt.
    var absender =
        MapperUtils.requireMappable(
            adtgekid.getAbsender(),
            "ADT_GEKID element 'Absender' must not be null - required for oBDS v3");
    var mengePatient =
        MapperUtils.requireMappable(
            adtgekid.getMengePatient(),
            "ADT_GEKID element 'Menge_Patient' must not be null - required for oBDS v3");
    var mengeMelder =
        MapperUtils.requireMappable(
            adtgekid.getMengeMelder(),
            "ADT_GEKID element 'Menge_Melder' must not be null - required for oBDS v3");

    OBDS obds = new OBDS();
    obds.setSchemaVersion("3.1.0");

    // In oBDSv2 nicht so definiert
    // Letztes Meldedatum aus oBDSv2 Menge_Meldung?
    mengePatient.getPatient().stream()
        .map(
            patient ->
                patient.getMengeMeldung().getMeldung().stream()
                    .map(ADTGEKID.MengePatient.Patient.MengeMeldung.Meldung::getMeldedatum)
                    .map(MapperUtils::mapDateString)
                    .filter(Optional::isPresent)
                    .map(Optional::get)
                    .findFirst())
        .filter(Optional::isPresent)
        .map(Optional::get)
        .findFirst()
        .ifPresent(
            datumTagOderMonatOderJahrOderNichtGenauTyp ->
                obds.setMeldedatum(datumTagOderMonatOderJahrOderNichtGenauTyp.getValue()));

    // Absender der Meldung
    obds.setAbsender(AbsenderMapper.map(absender));

    // Menge Patient
    var mappedMengePatient = new OBDS.MengePatient();
    mappedMengePatient
        .getPatient()
        .addAll(
            mengePatient.getPatient().stream()
                .map(
                    patient -> {
                      try {
                        return patientMapper.map(patient);
                      } catch (UnmappableItemException e) {
                        if (!ignoreUnmappable) {
                          throw e;
                        }
                        return null;
                      }
                    })
                .filter(Objects::nonNull)
                .filter(
                    patient ->
                        !ignoreUnmappable
                            || (null != patient.getMengeMeldung()
                                && !patient.getMengeMeldung().getMeldung().isEmpty()))
                .toList());
    obds.setMengePatient(mappedMengePatient);

    // Menge Melder
    var mappedMengeMelder = new OBDS.MengeMelder();
    mappedMengeMelder
        .getMelder()
        .addAll(mengeMelder.getMelder().stream().map(MelderMapper::map).toList());
    obds.setMengeMelder(mappedMengeMelder);

    return obds;
  }

  public <T> T readValue(String str, Class<T> clazz) throws JacksonException {
    if (!this.disableSchemaValidation && ADTGEKID.class == clazz) {
      SchemaValidator.isValid(str, SchemaValidator.SchemaVersion.ADT_GEKID_2_2_3);
    } else if (!this.disableSchemaValidation && OBDS.class == clazz) {
      // oBDS 3.1.0 only adds to 3.0.4, so its schema accepts messages of both versions
      SchemaValidator.isValid(str, SchemaValidator.SchemaVersion.OBDS_3_1_0);
    }

    if (clazz == ADTGEKID.class || clazz == OBDS.class) {
      return XML_MAPPER.readValue(str, clazz);
    }
    throw new IllegalArgumentException("Allowed classes are ADTGEKID and OBDS");
  }

  public String writeMappedXmlString(ADTGEKID obj) throws JacksonException {
    return writeXmlString(map(obj));
  }

  public String writeXmlString(OBDS obj) throws JacksonException {
    var xmlString = XML_MAPPER.writeValueAsString(obj);
    var result =
        String.format(
            "<?xml version=\"1.0\" encoding=\"utf-8\" ?>%s%s",
            System.lineSeparator(),
            xmlString.replace("<oBDS ", "<oBDS xmlns=\"http://www.basisdatensatz.de/oBDS/XML\" "));

    if (this.disableSchemaValidation || SchemaValidator.isValid(result, schemaVersionOf(obj))) {
      return result;
    }

    throw new SchemaValidatorException("Cannot validate result using oBDS schema");
  }

  private static SchemaValidator.SchemaVersion schemaVersionOf(OBDS obds) {
    return switch (obds.getSchemaVersion()) {
      case "3.0.5", "3.1.0" -> SchemaValidator.SchemaVersion.OBDS_3_1_0;
      case null, default -> SchemaValidator.SchemaVersion.OBDS_3_0_4;
    };
  }

  public static class Builder {
    private boolean ignoreUnmappable;
    private boolean fixMissingId;
    private boolean disableSchemaValidation = false;

    public Builder ignoreUnmappable(boolean ignoreUnmappable) {
      this.ignoreUnmappable = ignoreUnmappable;
      return this;
    }

    public Builder fixMissingId(boolean fixMissingId) {
      this.fixMissingId = fixMissingId;
      return this;
    }

    /**
     * This disables schema validation on input and output
     *
     * @param disableSchemaValidation Weather to disable schema validation or not
     * @return the configured builder
     */
    public Builder disableSchemaValidation(boolean disableSchemaValidation) {
      this.disableSchemaValidation = disableSchemaValidation;
      return this;
    }

    /**
     * This disables schema validation on input and output
     *
     * @return the configured builder
     */
    public Builder disableSchemaValidation() {
      return disableSchemaValidation(true);
    }

    public ObdsMapper build() {
      return new ObdsMapper(ignoreUnmappable, fixMissingId, disableSchemaValidation);
    }
  }
}
