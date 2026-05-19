package com.protomaps.basemap.layers;

import com.onthegomap.planetiler.FeatureCollector;
import com.onthegomap.planetiler.FeatureMerge;
import com.onthegomap.planetiler.ForwardingProfile;
import com.onthegomap.planetiler.VectorTile;
import com.onthegomap.planetiler.geo.GeometryException;
import com.onthegomap.planetiler.reader.SourceFeature;
import com.onthegomap.planetiler.reader.osm.OsmElement;
import com.onthegomap.planetiler.reader.osm.OsmRelationInfo;
import java.util.ArrayList;
import java.util.List;

// mapcanvas-fork: dedicated `routes` layer that emits one feature per Way
// per Hiking-Relation membership. Because all features of one relation share
// identical attributes (relation_id), FeatureMerge.mergeLineStrings groups
// them into a single MultiLineString per route and tile — so when zoomed
// out, marked hiking routes show up as continuous color bands rather than
// scattered segments left over after per-Way attribute filtering.
//
// Frontend uses this layer (source-layer: "routes") for the route-marker
// underlay. The Roads layer still carries route_network/ref on individual
// Ways for things like trail labels along a path.
public class Routes implements ForwardingProfile.OsmRelationPreprocessor,
  ForwardingProfile.LayerPostProcessor {

  public static final String LAYER_NAME = "routes";

  private record HikingRouteInfo(
    @Override long id,
    String network,
    String ref,
    String osmcColor
  ) implements OsmRelationInfo {}

  @Override
  public List<OsmRelationInfo> preprocessOsmRelation(OsmElement.Relation relation) {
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

  public void processOsm(SourceFeature sf, FeatureCollector features) {
    if (!sf.canBeLine()) {
      return;
    }
    // Hiking routes only traverse highways. Filter early to avoid emitting
    // route features on water/boundary lines that happen to be relation members.
    if (!sf.hasTag("highway")) {
      return;
    }

    for (var info : sf.relationInfo(HikingRouteInfo.class)) {
      HikingRouteInfo h = info.relation();
      if (h.network == null) {
        continue;
      }
      int minZoom = switch (h.network) {
        case "iwn" -> 6;
        case "nwn" -> 7;
        case "rwn" -> 9;
        default -> 11;
      };
      features.line(LAYER_NAME)
        // No setId — leaving it unset lets Planetiler group features by
        // attribute set during the merge step.
        .setAttr("route_network", h.network)
        .setAttr("route_ref", h.ref)
        .setAttr("route_osmc_color", h.osmcColor)
        .setAttr("relation_id", h.id)
        .setMinPixelSize(0)
        .setPixelTolerance(0)
        .setZoomRange(minZoom, 15);
    }
  }

  @Override
  public List<VectorTile.Feature> postProcess(int zoom, List<VectorTile.Feature> items) throws GeometryException {
    // Merge all features per attribute set (which uniquely identifies a
    // route by relation_id). min-length=0 so even sub-pixel members stay in.
    return FeatureMerge.mergeLineStrings(items, 0.0, 0.1, 4);
  }

  @Override
  public String name() {
    return LAYER_NAME;
  }

  private static int networkRank(String network) {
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

  // osmc:symbol format: `waycolor:background:foreground[:text[:textcolor]]`.
  // Extract first component (e.g. "red" out of "red:white:red_bar").
  private static String parseOsmcSymbolColor(String osmcSymbol) {
    if (osmcSymbol == null) {
      return null;
    }
    int colon = osmcSymbol.indexOf(':');
    return colon < 0 ? osmcSymbol : osmcSymbol.substring(0, colon);
  }
}
