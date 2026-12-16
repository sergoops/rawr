# rawr_embed_vendor_video_profiles(<output .inc>)
#
# Embeds every vendor_video/profiles/*.json as a raw string literal, one per
# line, in file-name order, for VendorVideoProfileJson.cpp. The vendor-video
# catalog is independent of camera/profiles/*.json: a broken file disables
# only Vendor Video, never the RAW camera profile.
function(rawr_embed_vendor_video_profiles OUTPUT)
  set(dir "${CMAKE_CURRENT_FUNCTION_LIST_DIR}/../vendor_video/profiles")
  file(GLOB profiles CONFIGURE_DEPENDS "${dir}/*.json")
  list(SORT profiles)
  set(body "// Generated from vendor_video/profiles/*.json by VendorVideoProfiles.cmake.\n")
  foreach(profile IN LISTS profiles)
    set_property(DIRECTORY APPEND PROPERTY CMAKE_CONFIGURE_DEPENDS "${profile}")
    file(READ "${profile}" json)
    string(APPEND body "R\"rawr_vv(${json})rawr_vv\",\n")
  endforeach()
  get_filename_component(out_dir "${OUTPUT}" DIRECTORY)
  file(MAKE_DIRECTORY "${out_dir}")
  file(CONFIGURE OUTPUT "${OUTPUT}" CONTENT "${body}" @ONLY)
endfunction()
