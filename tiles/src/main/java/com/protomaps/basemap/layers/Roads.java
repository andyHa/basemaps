package com.protomaps.basemap.layers;

import static com.protomaps.basemap.feature.Matcher.fromTag;
import static com.protomaps.basemap.feature.Matcher.getInteger;
import static com.protomaps.basemap.feature.Matcher.getString;
import static com.protomaps.basemap.feature.Matcher.rule;
import static com.protomaps.basemap.feature.Matcher.use;
import static com.protomaps.basemap.feature.Matcher.with;
import static com.protomaps.basemap.postprocess.LinkSimplify.linkSimplify;

import com.onthegomap.planetiler.FeatureCollector;
import com.onthegomap.planetiler.FeatureMerge;
import com.onthegomap.planetiler.ForwardingProfile;
import com.onthegomap.planetiler.VectorTile;
import com.onthegomap.planetiler.expression.MultiExpression;
import com.onthegomap.planetiler.geo.GeoUtils;
import com.onthegomap.planetiler.geo.GeometryException;
import com.onthegomap.planetiler.reader.SourceFeature;
import com.onthegomap.planetiler.reader.osm.OsmElement;
import com.onthegomap.planetiler.reader.osm.OsmRelationInfo;
import com.protomaps.basemap.feature.CountryCoder;
import com.protomaps.basemap.feature.FeatureId;
import com.protomaps.basemap.feature.Matcher;
import com.protomaps.basemap.geometry.Linear;
import com.protomaps.basemap.locales.CartographicLocale;
import com.protomaps.basemap.names.OsmNames;
import java.util.*;
import org.locationtech.jts.geom.LineString;

@SuppressWarnings("java:S1192")
public class Roads implements ForwardingProfile.LayerPostProcessor, ForwardingProfile.OsmRelationPreprocessor {

  private final CountryCoder countryCoder;

  public Roads(CountryCoder countryCoder) {
    this.countryCoder = countryCoder;
  }

  public static final String LAYER_NAME = "roads";

  private static final MultiExpression.Index<Map<String, Object>> osmKindsIndex = MultiExpression.of(List.of(
    rule(
      use("pm:kindDetail", fromTag("highway")),
      use("pm:highway", fromTag("highway"))
    ),
    rule(with("service"), use("pm:kindDetail", fromTag("service"))),

    rule(with("highway", "motorway"), use("pm:kind", "highway")),
    rule(with("highway", "motorway_link"), use("pm:kind", "highway")),

    rule(with("highway", "trunk"), use("pm:kind", "major_road")),
    rule(with("highway", "trunk_link"), use("pm:kind", "major_road")),
    rule(with("highway", "primary"), use("pm:kind", "major_road")),
    rule(with("highway", "primary_link"), use("pm:kind", "major_road")),
    rule(with("highway", "secondary"), use("pm:kind", "major_road")),
    rule(with("highway", "secondary_link"), use("pm:kind", "major_road")),
    rule(with("highway", "tertiary"), use("pm:kind", "major_road")),
    rule(with("highway", "tertiary_link"), use("pm:kind", "major_road")),

    rule(with("highway", "residential", "unclassified", "road", "raceway"), use("pm:kind", "minor_road")),
    rule(with("highway", "service"), use("pm:kind", "minor_road"), use("pm:kindDetail", "service")),
    rule(
      with("highway", "service"),
      with("service"),
      use("pm:kind", "minor_road"),
      use("pm:kindDetail", "service"),
      use("service", fromTag("service"))
    ),
    rule(with("highway", "pedestrian", "track", "corridor"), use("pm:kind", "path")),
    rule(
      with("highway", "path", "cycleway", "bridleway", "footway", "steps"),
      use("pm:kind", "path")
    ),
    rule(
      with("highway", "footway"),
      with("footway", "sidewalk", "crossing"),
      use("pm:kind", "path"),
      use("pm:kindDetail", fromTag("footway"))
    ),
    rule(
      with("highway", "corridor"),
      use("pm:kind", "path"),
      use("pm:kindDetail", "corridor") // fromTag("footway") fails tests
    )
  )).index();

  private static final MultiExpression.Index<Map<String, Object>> indexNonHighways = MultiExpression.of(List.of(
    rule(
      with("railway"),
      use("kind", "rail"),
      use("kindDetail", fromTag("railway")),
      use("minZoom", 11)
    ),
    rule(
      with("railway", "service"),
      use("minZoom", 13)
    ),
    rule(
      with("railway", "service"),
      with("service"),
      use("minZoom", 14)
    ),
    rule(
      with("""
          railway
          funicular
          light_rail
          miniature
          monorail
          narrow_gauge
          preserved
          subway
          tram
        """),
      use("minZoom", 14)
    ),
    rule(
      with("railway", "disused"),
      use("minZoom", 15)
    ),
    rule(
      with("railway"),
      with("""
          service
          yard
          siding
          crossover
        """),
      use("minZoom", 13)
    ),
    // mapcanvas-fork: Upstream emittiert nur aerialway=cable_car. Für
    // Wander-/Skikarten brauchen wir ALLE Lift-Typen (Gondeln, Sessel-,
    // Schlepp-, Tellerlifte). kindDetail trägt den konkreten Typ, falls das
    // Frontend später differenziert rendern will.
    rule(
      with("aerialway", "cable_car", "gondola", "mixed_lift", "chair_lift",
        "drag_lift", "t-bar", "j-bar", "platter", "rope_tow", "magic_carpet",
        "zip_line", "goods"),
      use("kind", "aerialway"),
      use("kindDetail", fromTag("aerialway")),
      use("minZoom", 11)
    ),
    // mapcanvas-fork: Berg-Standseilbahnen (railway=funicular) konzeptionell
    // wie Lifte behandeln — gleiche Funktion (Berg-Auffahrt), gehören auf
    // Outdoor-/Skikarten zur "Lifte"-Gruppe, nicht zu "Eisenbahn".
    // Diese Regel kommt NACH dem generischen `with("railway")` weiter oben,
    // gewinnt also bei der Key-Merge-Logik des Matchers (kind=rail wird
    // überschrieben auf kind=aerialway, minZoom 14 → 11).
    rule(
      with("railway", "funicular"),
      use("kind", "aerialway"),
      use("kindDetail", "funicular"),
      use("minZoom", 11)
    ),
    // mapcanvas-fork: Skipisten (downhill/nordic/skitour/Rodel/Winterwander).
    // Upstream rendert die gar nicht. kindDetail = piste:type, die
    // Schwierigkeit (novice/easy/intermediate/advanced/expert) kommt separat
    // als piste_difficulty Attribut im processOsmNonHighways-Emit dazu, fürs
    // Farb-Coding grün/blau/rot/schwarz. minZoom 12 — Pisten sind Detail-Zoom.
    rule(
      with("piste:type", "downhill", "nordic", "skitour", "sled", "hike",
        "sleigh", "ice_skate", "connection"),
      use("kind", "piste"),
      use("kindDetail", fromTag("piste:type")),
      use("minZoom", 12)
    ),
    rule(
      with("man_made", "pier"),
      use("kind", "path"),
      use("kindDetail", "pier"),
      use("minZoom", 13)
    ),
    rule(
      with("route", "ferry"),
      use("kind", "ferry"),
      use("minZoom", 11)
    ),
    rule(
      with("aeroway", "taxiway"),
      use("kind", "aeroway"),
      use("kindDetail", "taxiway"),
      use("minZoom", 10)
    ),
    rule(
      with("aeroway", "runway"),
      use("kind", "aeroway"),
      use("kindDetail", "runway"),
      use("minZoom", 9)
    )
  )).index();

  // Overture properties to Protomaps kind mapping

  private static final MultiExpression.Index<Map<String, Object>> overtureRoadKindsIndex =
    MultiExpression.ofOrdered(List.of(

      // Everything is undefined at first
      rule(use("pm:kind", "pm:undefined"), use("pm:kindDetail", "pm:undefined"), use("pm:highway", "pm:undefined")),

      // Pull detail from road class by default, also store in "pm:highway" for zoom grading
      rule(
        with("class"),
        use("pm:kind", fromTag("class")),
        use("pm:kindDetail", fromTag("class")),
        use("pm:highway", fromTag("class"))
      ),

      // Overwrite detail with subclass if it exists
      rule(
        with("class"),
        with("subclass"),
        use("pm:kindDetail", fromTag("subclass"))
      ),

      // Assign specific HighRoad kinds from class
      rule(with("class", "motorway", "motorway_link"), use("pm:kind", "highway")),
      rule(
        with("class", "trunk", "trunk_link", "primary", "primary_link", "secondary", "secondary_link", "tertiary",
          "tertiary_link"),
        use("pm:kind", "major_road")
      ),
      rule(with("class", "residential", "unclassified", "road", "raceway", "service"), use("pm:kind", "minor_road")),
      rule(
        with("class", "pedestrian", "track", "corridor", "path", "cycleway", "bridleway", "footway", "steps"),
        use("pm:kind", "path")
      ),

      // Assign kind_detail=service if appropriate
      rule(with("class", "service"), use("pm:kindDetail", "service"))

    )).index();

  private static final MultiExpression.Index<Map<String, Object>> overtureRailKindsIndex =
    MultiExpression.ofOrdered(List.of(

      // Everything is undefined at first
      rule(use("pm:kind", "pm:undefined"), use("pm:kindDetail", "pm:undefined"), use("pm:highway", "pm:undefined")),

      // Move Overture type=segment/subtype=rail class to kind_detail
      rule(with("class"), use("pm:kind", "rail"), use("pm:kindDetail", fromTag("class")))

    )).index();

  private static final MultiExpression.Index<Map<String, Object>> overtureWaterKindsIndex =
    MultiExpression.ofOrdered(List.of(

      // All Overture type=segment/subtype=water is going to be kind=ferry for now
      rule(use("pm:kind", "ferry"), use("pm:kindDetail", "pm:undefined"), use("pm:highway", "pm:undefined"))

    )).index();

  private static final MultiExpression.Index<Map<String, Object>> overtureAerowayKindsIndex =
    MultiExpression.ofOrdered(List.of(
      rule(use("pm:kind", "pm:undefined"), use("pm:kindDetail", "pm:undefined"), use("pm:highway", "pm:undefined")),
      rule(with("class", "runway"), use("pm:kind", "aeroway"), use("pm:kindDetail", "runway"),
        use("pm:highway", "aeroway")),
      rule(with("class", "taxiway"), use("pm:kind", "aeroway"), use("pm:kindDetail", "taxiway"),
        use("pm:highway", "aeroway")),
      rule(with("class", "taxilane"), use("pm:kind", "aeroway"), use("pm:kindDetail", "taxiway"),
        use("pm:highway", "aeroway"))
    )).index();

  // Protomaps kind/kind_detail to min_zoom mapping

  private static final MultiExpression.Index<Map<String, Object>> highwayZoomsIndex = MultiExpression.ofOrdered(List.of(

    // Everything is ~14 at first
    rule(use("pm:minzoom", 14), use("pm:minzoomName", 14), use("pm:minzoomShield", 12)),

    // Freeways show up earliest
    rule(with("pm:kind", "highway"), use("pm:minzoom", 3), use("pm:minzoomName", 11), use("pm:minzoomShield", 7)),
    rule(with("pm:kind", "highway"), with("pm:highway", "motorway_link"), use("pm:minzoomName", 11),
      use("pm:minzoomShield", 12)),

    // Major roads show up early also
    rule(with("pm:kind", "major_road"), with("pm:highway", "trunk"), use("pm:minzoom", 6), use("pm:minzoomName", 12),
      use("pm:minzoomShield", 8)),
    rule(with("pm:kind", "major_road"), with("pm:highway", "trunk_link"), use("pm:minzoom", 6),
      use("pm:minzoomName", 12),
      use("pm:minzoomShield", 12)),
    rule(with("pm:kind", "major_road"), with("pm:highway", "primary"), use("pm:minzoom", 7), use("pm:minzoomName", 12),
      use("pm:minzoomShield", 10)),
    rule(with("pm:kind", "major_road"), with("pm:highway", "primary_link"), use("pm:minzoom", 7),
      use("pm:minzoomName", 13),
      use("pm:minzoomShield", 11)),
    rule(with("pm:kind", "major_road"), with("pm:highway", "secondary"), use("pm:minzoom", 9),
      use("pm:minzoomName", 12),
      use("pm:minzoomShield", 11)),
    rule(with("pm:kind", "major_road"), with("pm:highway", "secondary_link"), use("pm:minzoom", 9),
      use("pm:minzoomName", 14),
      use("pm:minzoomShield", 13)),
    rule(with("pm:kind", "major_road"), with("pm:highway", "tertiary"), use("pm:minzoom", 9),
      use("pm:minzoomName", 13),
      use("pm:minzoomShield", 12)),
    rule(with("pm:kind", "major_road"), with("pm:highway", "tertiary_link"), use("pm:minzoom", 9),
      use("pm:minzoomName", 14),
      use("pm:minzoomShield", 13)),

    // Minor roads and paths show up a little early
    rule(with("pm:kind", "minor_road"), use("pm:minzoom", 12)),
    rule(with("pm:kind", "minor_road"), with("pm:kindDetail", "service"), use("pm:minzoom", 13)),

    rule(with("pm:kind", "path"), use("pm:minzoom", 12)),
    rule(with("pm:kind", "path"), with("pm:kindDetail", "path", "cycleway", "bridleway", "footway", "steps"),
      use("pm:minzoom", 13)),
    rule(with("pm:kind", "path"), with("pm:kindDetail", "sidewalk", "crossing", "corridor"), use("pm:minzoom", 14)),

    // Non-roads
    rule(with("pm:kind", "ferry"), use("pm:minzoom", 11)),
    rule(with("pm:kind", "rail"), use("pm:minzoom", 11)),
    rule(
      with("pm:kind", "rail"),
      with("pm:kindDetail", "funicular", "light_rail", "monorail", "narrow_gauge", "subway", "tram", "unknown"),
      use("pm:minzoom", 14)
    ),

    // Freeways in the US are special

    rule(
      with("pm:country", "US"),
      with("highway", "motorway", "motorway_link", "trunk", "trunk_link"),
      use("pm:minzoom", 7)
    ),
    rule(
      with("pm:country", "US"),
      with("_r_network_US:US"),
      use("pm:minzoom", 6)
    ),
    rule(
      with("pm:country", "US"),
      with("_r_network_US:I"),
      use("pm:minzoom", 3)
    )

  )).index();

  @Override
  public String name() {
    return LAYER_NAME;
  }

  // Hardcoded to US for now

  private record RouteRelationInfo(
    @Override long id,
    String network
  ) implements OsmRelationInfo {}

  // mapcanvas-fork: Wanderrouten (type=route, route=hiking). Network-Klasse,
  // Ref-Schild und osmc:symbol-Primärfarbe werden auf jeden Member-Way
  // propagiert. Frontend kann rot-weiß-rote Markierungs-Linie zeichnen
  // und Refs entlang der Route als Line-Label platzieren.
  private record HikingRouteInfo(
    @Override long id,
    String network,
    String ref,
    String osmcColor
  ) implements OsmRelationInfo {}

  private static int hikingNetworkRank(String network) {
    if (network == null) {
      return 0;
    }
    return switch (network) {
      case "iwn" -> 4;
      case "nwn" -> 3;
      case "rwn" -> 2;
      case "lwn" -> 1;
      default -> 0;
    };
  }

  // osmc:symbol-Format ist `waycolor:background:foreground[:text[:textcolor]]`.
  // Wir extrahieren die erste Komponente (z.B. "red" aus "red:white:red_bar").
  private static String parseOsmcSymbolColor(String osmcSymbol) {
    if (osmcSymbol == null) {
      return null;
    }
    int colon = osmcSymbol.indexOf(':');
    return colon < 0 ? osmcSymbol : osmcSymbol.substring(0, colon);
  }

  @Override
  public List<OsmRelationInfo> preprocessOsmRelation(OsmElement.Relation relation) {
    if (relation.hasTag("type", "route") && relation.hasTag("route", "road")) {
      return List.of(new RouteRelationInfo(
        relation.id(),
        relation.getString("network")
      ));
    }
    if (relation.hasTag("type", "route") && relation.hasTag("route", "hiking")) {
      return List.of(new HikingRouteInfo(
        relation.id(),
        relation.getString("network"),
        relation.getString("ref"),
        parseOsmcSymbolColor(relation.getString("osmc:symbol"))
      ));
    }
    return new ArrayList<>();
  }

  private void processOsmHighways(SourceFeature sf, FeatureCollector features) {

    if (!sf.hasTag("highway")) {
      return;
    }

    if (sf.hasTag("highway", "proposed", "abandoned", "razed", "demolished", "removed", "construction", "elevator")) {
      return;
    }

    String highway = sf.getString("highway");

    var locale = new CartographicLocale();

    for (var routeInfo : sf.relationInfo(RouteRelationInfo.class)) {
      RouteRelationInfo relation = routeInfo.relation();
      if (relation.network != null) {
        sf.setTag("_r_network_" + relation.network, "yes");
      }
    }

    try {
      var code = countryCoder.getCountryCode(sf.latLonGeometry());
      code.ifPresent(s -> sf.setTag("pm:country", s));
      locale = CountryCoder.getLocale(code);
    } catch (GeometryException e) {
      e.log("Failed to determine country code");
    }

    CartographicLocale.Shield shield = locale.getShield(sf);

    var matches = osmKindsIndex.getMatches(sf);

    String kind = getString(sf, matches, "pm:kind", "other");
    String kindDetail = getString(sf, matches, "pm:kindDetail", "");
    int minZoom;
    int minZoomShieldText;
    int minZoomNames;

    // Calculate minZoom using zooms indexes
    var sf2 = new Matcher.SourceFeatureWithComputedTags(
      sf,
      Map.of("pm:kind", kind, "pm:kindDetail", kindDetail, "pm:highway", highway)
    );
    var zoomMatches = highwayZoomsIndex.getMatches(sf2);

    // Initial minZoom
    minZoom = getInteger(sf2, zoomMatches, "pm:minzoom", 99);
    minZoomShieldText = getInteger(sf2, zoomMatches, "pm:minzoomShield", 99);
    minZoomNames = getInteger(sf2, zoomMatches, "pm:minzoomName", 99);

    // mapcanvas-fork: upstream demoted alle access=private/no Wege auf min_zoom 15.
    // Im Alpenraum sind viele Wanderwege so getaggt (Privatgrundstück / kein Kfz),
    // haben aber foot=yes oder sac_scale gesetzt — für Wanderkarten sind das die
    // wichtigsten Wege. Ein Demote killt sie aus dem Tile, der Pfad erscheint
    // erst beim weiten Reinzoomen. Schutz: bei foot=yes/designated/permissive
    // ODER vorhandenem sac_scale-Tag bleibt der ursprüngliche minZoom erhalten.
    boolean isHikingTrail = sf.hasTag("foot", "yes", "designated", "permissive")
                         || sf.hasTag("sac_scale");
    minZoom = (sf.hasTag("access", "private", "no") && !isHikingTrail)
        ? Math.max(minZoom, 15)
        : minZoom;

    var feat = features.line("roads")
      .setId(FeatureId.create(sf))
      .setAttr("kind", kind)
      // To power better client label collisions
      .setAttr("min_zoom", minZoom + 1)
      .setAttrWithMinzoom("ref", sf.getString("ref"), minZoomShieldText)
      .setAttrWithMinzoom("shield_text", shield.text(), minZoomShieldText)
      .setAttrWithMinzoom("network", shield.network(), minZoomShieldText)
      .setAttrWithMinzoom("oneway", sf.getString("oneway"), 14)
      .setAttrWithMinzoom("access", sf.getTag("access"), 15)
      // temporary attribute that gets removed in the post-process step
      .setAttr("pm:highway", highway)
      .setAttr("sort_rank", 400)
      .setMinPixelSize(0)
      .setPixelTolerance(0)
      .setMinZoom(minZoom);

    if (!kindDetail.isEmpty()) {
      feat.setAttr("kind_detail", kindDetail);
    } else {
      feat.setAttr("kind_detail", highway);
    }

    // mapcanvas-fork: Hiking-Route-Relations auf JEDEN highway-Way propagieren,
    // egal ob path, minor_road oder major_road. Wenn eine Wanderroute kurz
    // über ein Asphalt-Stück läuft, soll die Markierung dort weiter sichtbar
    // sein. Bei mehreren Parent-Routes gewinnt die höchste Netzwerk-Klasse
    // (iwn > nwn > rwn > lwn).
    String routeNetwork = null;
    String routeRef = null;
    String routeOsmcColor = null;
    int netRank = -1;
    for (var hikingInfo : sf.relationInfo(HikingRouteInfo.class)) {
      HikingRouteInfo info = hikingInfo.relation();
      int rank = hikingNetworkRank(info.network);
      if (rank > netRank) {
        netRank = rank;
        routeNetwork = info.network;
        routeRef = info.ref;
        routeOsmcColor = info.osmcColor;
      }
    }
    if (routeNetwork != null) {
      feat.setAttr("route_network", routeNetwork);
      feat.setAttr("route_ref", routeRef);
      feat.setAttr("route_osmc_color", routeOsmcColor);

      // mapcanvas-fork: minZoom-Boost für Member-Ways einer Route, damit beim
      // Rauszoomen nicht einzelne Abschnitte wegfallen sondern die ganze
      // Route entweder drin oder draußen ist. International/national wichtige
      // Routen kommen früher rein (mehr Tile-Bytes wert), regional/lokal
      // bleiben bei Default-Zoom.
      int routeMinZoom = switch (routeNetwork) {
        case "iwn" -> 6;
        case "nwn" -> 7;
        case "rwn" -> 9;
        default -> minZoom;
      };
      if (routeMinZoom < minZoom) {
        minZoom = routeMinZoom;
        feat.setMinZoom(minZoom);
      }
    }

    // mapcanvas-fork: Wanderkarten-Detail-Tags nur auf path-Features.
    // sac_scale → T1-T6-Schwierigkeit (Linienfarbe im Frontend).
    // trail_visibility → Dash-Dichte (excellent/good = dicht, no = spärlich).
    // surface → Asphalt-vs-Schotter-Differenzierung.
    // width → Breitweg-Heuristik (Fallback für Pfade ohne sac_scale).
    // informal → Trampelpfad-Hint, im Frontend dünner/heller rendern.
    // Coverage in Alpen ~60-80% (sac_scale), ~20-40% (trail_visibility);
    // außerhalb sporadisch — Frontend muss null-defensiv sein.
    if (kind.equals("path")) {
      feat.setAttr("sac_scale", sf.getString("sac_scale"));
      feat.setAttr("trail_visibility", sf.getString("trail_visibility"));
      feat.setAttr("surface", sf.getString("surface"));
      feat.setAttr("width", sf.getString("width"));
      if (sf.hasTag("informal", "yes")) {
        feat.setAttr("informal", true);
      }
    }

    // Core OSM tags for different kinds of places
    if (kind.equals("other") && sf.hasTag("service")) {
      feat.inheritAttrFromSource("service");
    }

    if (sf.hasTag("highway", "motorway_link", "trunk_link", "primary_link", "secondary_link",
      "tertiary_link")) {
      feat.setAttr("is_link", true);
    }

    // Set "brunnel" (bridge / tunnel) property where "level" = 1 is a bridge, 0 is ground level, and -1 is a tunnel
    // Because of MapLibre performance and draw order limitations, generally the boolean is sufficent
    if (sf.hasTag("bridge") && !sf.hasTag("bridge", "no")) {
      feat.setAttrWithMinzoom("is_bridge", true, 12);
    } else if (sf.hasTag("tunnel") && !sf.hasTag("tunnel", "no")) {
      feat.setAttrWithMinzoom("is_tunnel", true, 12);
    }

    // Server sort features so client label collisions are pre-sorted
    feat.setSortKey(minZoom);

    OsmNames.setOsmNames(feat, sf, minZoomNames);
  }

  private void processOsmNonHighways(SourceFeature sf, FeatureCollector features) {

    if (sf.hasTag("building")) {
      // see https://github.com/protomaps/basemaps/issues/249
      return;
    }

    if (sf.hasTag("railway", "abandoned", "razed", "demolished", "removed", "construction", "platform", "platform_edge",
      "proposed")) {
      return;
    }

    var matches = indexNonHighways.getMatches(sf);
    if (matches.isEmpty()) {
      return;
    }

    int minZoom = getInteger(sf, matches, "minZoom", 11);
    String kind = getString(sf, matches, "kind", "other");
    String kindDetail = getString(sf, matches, "kindDetail", "");


    var feature = features.line(this.name())
      .setId(FeatureId.create(sf))
      .setAttr("kind", kind)
      // Used for client-side label collisions
      .setAttr("min_zoom", minZoom + 1)
      .setAttr("network", sf.getString("network"))
      .setAttr("ref", sf.getString("ref"))
      .setAttr("route", sf.getString("route"))
      .setAttr("service", sf.getString("service"))
      .setAttr("sort_rank", 400)
      .setMinPixelSize(0)
      .setPixelTolerance(0)
      .setZoomRange(minZoom, 15);

    // mapcanvas-fork: Piste-Schwierigkeit (novice/easy/intermediate/advanced/
    // expert/freeride) fürs Farb-Coding im Frontend — nur auf echten Pisten.
    if (kind.equals("piste")) {
      feature.setAttr("piste_difficulty", sf.getString("piste:difficulty"));
    }

    if (!kindDetail.isEmpty()) {
      feature.setAttr("kind_detail", kindDetail);
    }

    // Set "brunnel" (bridge / tunnel) property where "level" = 1 is a bridge, 0 is ground level, and -1 is a tunnel
    // Because of MapLibre performance and draw order limitations, generally the boolean is sufficent
    // See also: "layer" for more complicated ±6 layering for more sophisticated graphics libraries
    if (sf.hasTag("bridge") && !sf.hasTag("bridge", "no")) {
      feature.setAttrWithMinzoom("is_bridge", true, 12);
    } else if (sf.hasTag("tunnel") && !sf.hasTag("tunnel", "no")) {
      feature.setAttrWithMinzoom("is_tunnel", true, 12);
    }

    // Too many small pier lines otherwise
    if (kindDetail.equals("pier")) {
      feature.setMinPixelSize(2);
    }

    // Server sort features so client label collisions are pre-sorted
    feature.setSortKey(minZoom);

    OsmNames.setOsmNames(feature, sf, 12);
  }

  public void processOsm(SourceFeature sf, FeatureCollector features) {
    if (!sf.canBeLine()) {
      return;
    }

    processOsmHighways(sf, features);
    processOsmNonHighways(sf, features);

  }

  /**
   * Represents properties that can apply to a segment of a road
   */
  private static class OvertureSegmentProperties {
    boolean isBridge;
    boolean isTunnel;
    boolean isOneway;
    boolean isLink;
    Integer level;

    OvertureSegmentProperties() {
      this.isBridge = false;
      this.isTunnel = false;
      this.isOneway = false;
      this.isLink = false;
      this.level = null;
    }
  }

  public void processOverture(SourceFeature sf, FeatureCollector features) {
    if ("base".equals(sf.getString("theme")) && "infrastructure".equals(sf.getString("type"))) {
      if (!"airport".equals(sf.getString("subtype")))
        return;

      List<Map<String, Object>> kindMatches = overtureAerowayKindsIndex.getMatches(sf);
      String kind = getString(sf, kindMatches, "pm:kind", "pm:undefined");
      String kindDetail = getString(sf, kindMatches, "pm:kindDetail", "pm:undefined");
      if ("pm:undefined".equals(kind))
        return;

      int minZoom = "runway".equals(kindDetail) ? 9 : 10;
      String name = sf.getString("names.primary");

      if (!sf.canBePolygon()) {
        try {
          LineString line = (LineString) sf.latLonGeometry();
          emitOvertureFeature(features, sf, line, kind, kindDetail, name, "aeroway", minZoom,
            new OvertureSegmentProperties());
        } catch (GeometryException e) {
          /* skip */ }
      }
      return;
    }

    // Filter by type field - Overture transportation theme
    if (!"transportation".equals(sf.getString("theme"))) {
      return;
    }

    if (!"segment".equals(sf.getString("type"))) {
      return;
    }

    List<Map<String, Object>> kindMatches;

    String subtype = sf.getString("subtype");
    if ("road".equals(subtype)) {
      kindMatches = overtureRoadKindsIndex.getMatches(sf);
    } else if ("rail".equals(subtype)) {
      kindMatches = overtureRailKindsIndex.getMatches(sf);
    } else if ("water".equals(subtype)) {
      kindMatches = overtureWaterKindsIndex.getMatches(sf);
    } else {
      return;
    }

    String name = sf.getString("names.primary");
    String kind = getString(sf, kindMatches, "pm:kind", "pm:undefined");
    String kindDetail = getString(sf, kindMatches, "pm:kindDetail", "pm:undefined");
    String highway = getString(sf, kindMatches, "pm:highway", "pm:undefined");
    Integer minZoom;

    // Quickly eliminate any features with non-matching tags
    if ("pm:undefined".equals(kind))
      return;

    // Calculate minZoom using zooms indexes
    var sf2 = new Matcher.SourceFeatureWithComputedTags(
      sf,
      Map.of("pm:kind", kind, "pm:kindDetail", kindDetail, "pm:highway", highway)
    );
    var zoomMatches = highwayZoomsIndex.getMatches(sf2);

    // Initial minZoom
    minZoom = getInteger(sf2, zoomMatches, "pm:minzoom", 99);

    // Collect all split points from all property arrays
    List<Double> splitPoints = new ArrayList<>();
    collectOvertureSplitPoints(sf.getTag("road_flags"), splitPoints);
    collectOvertureSplitPoints(sf.getTag("rail_flags"), splitPoints);
    collectOvertureSplitPoints(sf.getTag("access_restrictions"), splitPoints);
    collectOvertureSplitPoints(sf.getTag("level_rules"), splitPoints);

    // Get the original geometry - use latLonGeometry for consistency with test infrastructure
    try {
      LineString originalLine = (LineString) sf.latLonGeometry();

      // If no split points, process as single feature
      if (splitPoints.isEmpty()) {
        emitOvertureFeature(features, sf, originalLine, kind, kindDetail, name, highway, minZoom,
          extractOvertureSegmentProperties(sf, 0.0, 1.0));
        return;
      }

      // Split the line and emit features for each segment
      List<LineString> splitGeometries = Linear.splitAtFractions(originalLine, splitPoints);
      List<Linear.Segment> segments = Linear.createSegments(splitPoints);

      for (int i = 0; i < segments.size() && i < splitGeometries.size(); i++) {
        Linear.Segment seg = segments.get(i);
        LineString segmentGeom = splitGeometries.get(i);
        OvertureSegmentProperties props = extractOvertureSegmentProperties(sf, seg.start, seg.end);

        emitOvertureFeature(features, sf, segmentGeom, kind, kindDetail, name, highway, minZoom, props);
      }

    } catch (GeometryException e) {
      // Skip features with geometry problems
    }
  }

  /**
   * Emit a road feature with given geometry and properties
   */
  @java.lang.SuppressWarnings("java:S107")
  private void emitOvertureFeature(FeatureCollector features, SourceFeature sf, LineString geometry,
    String kind, String kindDetail, String name, String highway, int minZoom,
    OvertureSegmentProperties props) {

    // Transform geometry from lat/lon to world coordinates for rendering
    LineString worldGeometry = (LineString) GeoUtils.latLonToWorldCoords(geometry);

    var feat = features.geometry(this.name(), worldGeometry)
      .setId(FeatureId.create(sf))
      .setAttr("kind", kind)
      .setAttr("kind_detail", kindDetail)
      .setAttr("name", name)
      .setAttr("min_zoom", minZoom + 1)
      // temporary attribute that gets removed in the post-process step
      .setAttr("pm:highway", highway)
      .setAttr("sort_rank", 400)
      .setMinPixelSize(0)
      .setPixelTolerance(0)
      .setZoomRange(Math.min(minZoom, 15), 15);

    if (props.isOneway) {
      feat.setAttrWithMinzoom("oneway", "yes", 14);
    }

    if (props.isLink) {
      feat.setAttr("is_link", true);
    }

    if (props.isBridge) {
      feat.setAttrWithMinzoom("is_bridge", true, 12);
    }

    if (props.isTunnel) {
      feat.setAttrWithMinzoom("is_tunnel", true, 12);
    }

    if (props.level != null) {
      feat.setAttr("level", props.level);
    }
  }

  /**
   * Collect all split points from road_flags, rail_flags, access_restrictions, and level_rules
   */
  @java.lang.SuppressWarnings("java:S135")
  private void collectOvertureSplitPoints(Object segmentsObj, List<Double> splitPoints) {
    if (!(segmentsObj instanceof List)) {
      return;
    }
    @SuppressWarnings("unchecked") List<Object> segmentList = (List<Object>) segmentsObj;
    for (Object segmentObj : segmentList) {
      if (!(segmentObj instanceof Map)) {
        continue;
      }
      @SuppressWarnings("unchecked") Map<String, Object> flag = (Map<String, Object>) segmentObj;
      Object betweenObj = flag.get("between");
      if (!(betweenObj instanceof List)) {
        continue;
      }
      @SuppressWarnings("unchecked") List<?> between = (List<?>) betweenObj;
      if (between.size() >= 2 && between.get(0) instanceof Number && between.get(1) instanceof Number) {
        splitPoints.add(((Number) between.get(0)).doubleValue());
        splitPoints.add(((Number) between.get(1)).doubleValue());
      }
    }
  }

  private void extractOvertureSegmentFlags(OvertureSegmentProperties props, Map<String, Object> flag, double start,
    double end) {
    Object valuesObj = flag.get("values");
    Object betweenObj = flag.get("between");

    // Determine the range this flag applies to
    double rangeStart = 0.0;
    double rangeEnd = 1.0;
    if (betweenObj instanceof List) {
      @SuppressWarnings("unchecked") List<?> between = (List<?>) betweenObj;
      if (between.size() >= 2 && between.get(0) instanceof Number && between.get(1) instanceof Number) {
        rangeStart = ((Number) between.get(0)).doubleValue();
        rangeEnd = ((Number) between.get(1)).doubleValue();
      }
    }

    // Check if this segment overlaps with the flag's range
    if (Linear.overlaps(start, end, rangeStart, rangeEnd) && valuesObj instanceof List) {
      @SuppressWarnings("unchecked") List<String> values = (List<String>) valuesObj;
      if (values.contains("is_bridge")) {
        props.isBridge = true;
      }
      if (values.contains("is_tunnel")) {
        props.isTunnel = true;
      }
      if (values.contains("is_link")) {
        props.isLink = true;
      }
    }
  }

  private void extractOvertureSegmentRestrictions(OvertureSegmentProperties props, Map<String, Object> restriction,
    double start, double end) {
    String accessType = (String) restriction.get("access_type");
    if (!"denied".equals(accessType)) {
      return;
    }

    Object whenObj = restriction.get("when");
    if (whenObj instanceof Map) {
      @SuppressWarnings("unchecked") Map<String, Object> when = (Map<String, Object>) whenObj;
      String heading = (String) when.get("heading");

      if ("backward".equals(heading)) {
        // Determine the range this restriction applies to
        double rangeStart = 0.0;
        double rangeEnd = 1.0;
        Object betweenObj = restriction.get("between");
        if (betweenObj instanceof List) {
          @SuppressWarnings("unchecked") List<?> between = (List<?>) betweenObj;
          if (between.size() >= 2 && between.get(0) instanceof Number && between.get(1) instanceof Number) {
            rangeStart = ((Number) between.get(0)).doubleValue();
            rangeEnd = ((Number) between.get(1)).doubleValue();
          }
        }

        if (Linear.overlaps(start, end, rangeStart, rangeEnd)) {
          props.isOneway = true;
        }
      }
    }
  }

  private void extractOvertureSegmentLevels(OvertureSegmentProperties props, Map<String, Object> rule, double start,
    double end) {
    Object valueObj = rule.get("value");
    if (valueObj instanceof Number number) {
      Integer levelValue = number.intValue();

      // Determine the range this level applies to
      double rangeStart = 0.0;
      double rangeEnd = 1.0;
      Object betweenObj = rule.get("between");
      if (betweenObj instanceof List) {
        @SuppressWarnings("unchecked") List<?> between = (List<?>) betweenObj;
        if (between.size() >= 2 && between.get(0) instanceof Number && between.get(1) instanceof Number) {
          rangeStart = ((Number) between.get(0)).doubleValue();
          rangeEnd = ((Number) between.get(1)).doubleValue();
        }
      }

      if (Linear.overlaps(start, end, rangeStart, rangeEnd)) {
        props.level = levelValue;
      }
    }
  }

  /**
   * Extract properties that apply to a segment defined by [start, end] fractional positions
   */
  private OvertureSegmentProperties extractOvertureSegmentProperties(SourceFeature sf, double start, double end) {
    OvertureSegmentProperties props = new OvertureSegmentProperties();

    for (String segmentsKey : List.of("road_flags", "rail_flags", "access_restrictions", "level_rules")) {
      Object segmentsObj = sf.getTag(segmentsKey);
      if (!(segmentsObj instanceof List)) {
        continue;
      }
      @SuppressWarnings("unchecked") List<Object> segmentList = (List<Object>) segmentsObj;
      for (Object segmentObj : segmentList) {
        if (!(segmentObj instanceof Map)) {
          continue;
        }
        if ("road_flags".equals(segmentsKey) || "rail_flags".equals(segmentsKey)) {
          @SuppressWarnings("unchecked") Map<String, Object> flag = (Map<String, Object>) segmentObj;
          extractOvertureSegmentFlags(props, flag, start, end);

        } else if ("access_restrictions".equals(segmentsKey)) {
          @SuppressWarnings("unchecked") Map<String, Object> restriction = (Map<String, Object>) segmentObj;
          extractOvertureSegmentRestrictions(props, restriction, start, end);

        } else if ("level_rules".equals(segmentsKey)) {
          @SuppressWarnings("unchecked") Map<String, Object> rule = (Map<String, Object>) segmentObj;
          extractOvertureSegmentLevels(props, rule, start, end);
        }
      }
    }

    return props;
  }

  @Override
  public List<VectorTile.Feature> postProcess(int zoom, List<VectorTile.Feature> items) throws GeometryException {
    // limit the application of LinkSimplify to where cloverleafs are unlikely to be at tile edges.
    if (zoom < 12) {
      items = linkSimplify(items, "pm:highway", "motorway", "motorway_link");
      items = linkSimplify(items, "pm:highway", "trunk", "trunk_link");
      items = linkSimplify(items, "pm:highway", "primary", "primary_link");
      items = linkSimplify(items, "pm:highway", "secondary", "secondary_link");
    }

    for (var item : items) {
      item.tags().remove("pm:highway");
    }

    // mapcanvas-fork: route-tagged Features separat mergen mit min-length=0,
    // damit markierte Wanderrouten bei niedrigem Zoom als durchgängiges
    // Farbband sichtbar bleiben statt abschnittsweise wegzufallen.
    // Restliche Roads mit Standard-Filter (0.5px Minimum) — kurze unbedeutende
    // Stiche fliegen weiter raus, hält Tile-Größe in Schach.
    List<VectorTile.Feature> routeItems = new ArrayList<>();
    List<VectorTile.Feature> otherItems = new ArrayList<>();
    for (var item : items) {
      if (item.tags().get("route_network") != null) {
        routeItems.add(item);
      } else {
        otherItems.add(item);
      }
    }
    otherItems = FeatureMerge.mergeLineStrings(otherItems, 0.5, 0.1, 4);
    routeItems = FeatureMerge.mergeLineStrings(routeItems, 0.0, 0.1, 4);

    List<VectorTile.Feature> combined = new ArrayList<>(otherItems.size() + routeItems.size());
    combined.addAll(otherItems);
    combined.addAll(routeItems);
    return combined;
  }
}
