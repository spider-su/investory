package com.smartbox.investory.ui.longterm;

import com.smartbox.investory.longterm.application.service.BondReinvestmentService;
import java.math.BigDecimal;
import java.time.LocalDate;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.*;

@Controller
public class BondReinvestmentController {
  private final BondReinvestmentService drafts;
  private final LongTermAssetsClient assets;

  public BondReinvestmentController(BondReinvestmentService drafts, LongTermAssetsClient assets) {
    this.drafts = drafts;
    this.assets = assets;
  }

  @GetMapping("/portfolios/{portfolioId}/long-term-assets/reinvestments")
  public String list(@PathVariable Long portfolioId, Model model) {
    model.addAttribute("portfolioId", portfolioId);
    model.addAttribute("drafts", drafts.list(portfolioId));
    model.addAttribute("bonds", assets.overview(portfolioId, LocalDate.now()).groups().stream().flatMap(g -> g.assets().stream()).filter(a -> a.type() == com.smartbox.investory.longterm.api.model.LongTermAssetType.BOND).toList());
    return "bond-reinvestments";
  }

  @PostMapping("/portfolios/{portfolioId}/long-term-assets/reinvestments/{bondId}")
  public String save(@PathVariable Long portfolioId, @PathVariable Long bondId, @RequestParam BigDecimal value, @RequestParam BigDecimal rate, @RequestParam LocalDate maturity) {
    drafts.save(portfolioId, bondId, value, rate.movePointLeft(2), maturity);
    return "redirect:/portfolios/" + portfolioId + "/long-term-assets/reinvestments";
  }

  @PostMapping("/portfolios/{portfolioId}/long-term-assets/reinvestments/{bondId}/confirm")
  public String confirm(@PathVariable Long portfolioId, @PathVariable Long bondId) {
    drafts.confirm(portfolioId, bondId);
    return "redirect:/portfolios/" + portfolioId + "/long-term-assets/reinvestments";
  }
}
