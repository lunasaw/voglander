package io.github.lunasaw.voglander.web.api.image;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import io.github.lunasaw.voglander.common.constant.ApiConstant;
import io.github.lunasaw.voglander.common.constant.image.ImageConstant;
import io.github.lunasaw.voglander.common.domain.AjaxResult;
import io.github.lunasaw.voglander.service.tianyan.AdministrativeRegionLookup;
import io.github.lunasaw.voglander.service.image.ImageCollectionRegionService;
import io.github.lunasaw.voglander.service.image.ImageCollectionRegionService.Camera;
import io.github.lunasaw.voglander.service.image.ImageCollectionRegionService.Directory;
import io.github.lunasaw.voglander.service.tianyan.TianyanRegionCatalog.AdministrativeRegion;

@RestController
@ConditionalOnProperty(prefix = "voglander.image", name = "enabled", havingValue = "true", matchIfMissing = true)
@RequestMapping(ApiConstant.API_INDEX_V1 + "/image-collection-tasks/regions")
public class ImageCollectionRegionController {
    private final ImageActorResolver auth;
    private final ImageCollectionRegionService service;

    public ImageCollectionRegionController(ImageActorResolver auth, ImageCollectionRegionService service) {
        this.auth = auth;
        this.service = service;
    }

    @GetMapping
    public AjaxResult<Directory<AdministrativeRegion>> directory(HttpServletRequest request,
        @RequestParam(required = false) String parentCode, @RequestParam(required = false) String regionVersion) {
        requireDirectory(request);
        return AjaxResult.success(service.directory(parentCode, regionVersion));
    }

    private void requireDirectory(HttpServletRequest request) {
        var actor = auth.resolve(request.getHeader("Authorization"));
        // Both task listing and task creation use the public geography, not each other's capabilities.
        if (actor.getPermissions() == null || !actor.getPermissions().contains(ImageConstant.PERMISSION_COLLECTION_CREATE)) {
            auth.require(actor, ImageConstant.PERMISSION_COLLECTION_QUERY);
        }
    }

    @org.springframework.beans.factory.annotation.Autowired
    private AdministrativeRegionLookup regionLookup;

    @GetMapping("/lookup")
    public AjaxResult<AdministrativeRegionLookup.Result> lookup(HttpServletRequest request,
        @RequestParam String q, @RequestParam(required = false) String regionVersion,
        @RequestParam(required = false) String source) {
        requireDirectory(request);
        return AjaxResult.success(regionLookup.lookup(q, regionVersion, source));
    }

    @GetMapping("/{regionCode}/cameras")
    public AjaxResult<Directory<Camera>> candidates(HttpServletRequest request,
        @PathVariable String regionCode, @RequestParam String regionVersion) {
        auth.require(auth.resolve(request.getHeader("Authorization")), ImageConstant.PERMISSION_COLLECTION_CREATE);
        return AjaxResult.success(service.candidates(regionCode, regionVersion));
    }
}
