package com.jdr1128.shopping.domain.payment.controller;

import com.jdr1128.shopping.domain.payment.dto.InventoryDiagnosticResponse;
import com.jdr1128.shopping.domain.payment.service.InventoryDiagnosticService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/admin/products")
public class AdminInventoryDiagnosticController {
    private final InventoryDiagnosticService inventory;

    public AdminInventoryDiagnosticController(InventoryDiagnosticService inventory) {
        this.inventory = inventory;
    }

    @GetMapping("/{productId}/inventory-diagnostic")
    public InventoryDiagnosticResponse inspect(@PathVariable Long productId) {
        return inventory.inspect(productId);
    }
}
