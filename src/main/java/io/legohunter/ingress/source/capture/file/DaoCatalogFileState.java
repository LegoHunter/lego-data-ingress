package io.legohunter.ingress.source.capture.file;

import io.legohunter.data.dao.ExternalCatalogItemDao;
import io.legohunter.data.dao.ExternalCategoryDao;
import io.legohunter.data.dto.ExternalCategory;
import lombok.RequiredArgsConstructor;

import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

@RequiredArgsConstructor
public class DaoCatalogFileState implements CatalogFileState {
    private final ExternalCatalogItemDao externalCatalogItemDao;
    private final ExternalCategoryDao externalCategoryDao;

    @Override
    public int knownRows(CatalogFile file) {
        if (file.categories()) {
            return categoryKeys(file.externalServiceId()).size();
        }
        return externalCatalogItemDao.countByExternalServiceIdAndItemTypeCode(
                file.externalServiceId(), file.itemTypeCode());
    }

    @Override
    public Set<String> categoryKeys(int externalServiceId) {
        return externalCategoryDao.findAll().stream()
                .filter(category -> Objects.equals(category.getExternalServiceId(), externalServiceId))
                .map(ExternalCategory::getExternalCategoryKey)
                .collect(Collectors.toSet());
    }
}
