package com.option.domain.model.controller

import com.option.domain.market.vo.SymbolGroup
import com.option.domain.model.dto.response.ChartResponse
import com.option.domain.model.dto.response.DashboardResponse
import com.option.domain.model.dto.response.HitRateResponse
import com.option.domain.model.dto.response.ScreenerResponse
import com.option.domain.model.dto.response.TickerDetailResponse
import com.option.domain.model.dto.response.TickerItemResponse
import com.option.domain.model.service.DashboardService
import com.option.domain.model.service.HitRateService
import com.option.domain.model.service.TickerService
import com.option.domain.model.vo.HitRateEvent
import com.option.domain.model.vo.HitRateMode
import com.option.domain.model.vo.HitRateState
import com.option.global.apiPayLoad.response.ApiResponse
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.tags.Tag
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController

@Tag(name = "모델 결과", description = "오늘 시장, 종목 상세, 차트, 종목 목록, 종목 찾기, 과거 성적")
@RestController
@RequestMapping("/api")
class ModelController(
    private val dashboardService: DashboardService,
    private val tickerService: TickerService,
    private val hitRateService: HitRateService,
) {
    @Operation(
        summary = "오늘 시장",
        description = "마지막 공개 발표의 SPY 분석, 지수 4개, 섹터 11개, 등급 변화, 결과 카드, CNN, 폭, 일정, 위험도. 공개 발표가 없으면 404 M001입니다.",
    )
    @GetMapping("/dashboard")
    fun getDashboard(): ApiResponse<DashboardResponse> = ApiResponse.ok(dashboardService.getDashboard())

    @Operation(summary = "종목 목록", description = "q를 빼면 마지막 공개 발표의 종목 전체, 있으면 심볼 앞부분으로 20개까지 찾습니다.")
    @GetMapping("/tickers")
    fun getTickers(@RequestParam(required = false) q: String?): ApiResponse<List<TickerItemResponse>> =
        ApiResponse.ok(tickerService.getTickers(q))

    @Operation(
        summary = "종목 찾기",
        description = "마지막 공개 발표의 전체 종목. 등급, 범주, 직전 발표 판단, 기준일 종가, 등락률, 최근 20거래일 종가. 공개 발표가 없으면 404 M001입니다.",
    )
    @GetMapping("/tickers/screener")
    fun getScreener(): ApiResponse<ScreenerResponse> = ApiResponse.ok(tickerService.getScreener())

    @Operation(summary = "종목 상세", description = "분석, 지표 26개, 옵션 값. 없는 종목은 404 M003입니다.")
    @GetMapping("/tickers/{symbol}")
    fun getTicker(@PathVariable symbol: String): ApiResponse<TickerDetailResponse> =
        ApiResponse.ok(tickerService.getTicker(symbol.uppercase()))

    @Operation(summary = "차트", description = "최근 260봉, 봉에서 다시 계산한 선, 일목 미래 26칸, 발표 때 저장한 값. 없는 종목은 404 M003입니다.")
    @GetMapping("/tickers/{symbol}/chart")
    fun getChart(@PathVariable symbol: String): ApiResponse<ChartResponse> =
        ApiResponse.ok(tickerService.getChart(symbol.uppercase()))

    @Operation(
        summary = "과거 성적",
        description = "조건 하나의 과거 성적 화면 전체. 조건을 빼면 전체이고, 표에 없는 값은 400 C001입니다.",
    )
    @GetMapping("/hit-rates")
    fun getHitRates(
        @RequestParam(defaultValue = "5") horizon: Int,
        @RequestParam(defaultValue = "LIVE") mode: HitRateMode,
        @RequestParam(required = false) group: SymbolGroup?,
        @RequestParam(required = false) event: HitRateEvent?,
        @RequestParam(required = false) valid: Int?,
        @RequestParam(required = false) state: HitRateState?,
    ): ApiResponse<HitRateResponse> =
        ApiResponse.ok(hitRateService.getHitRates(horizon, mode, group, event, valid, state))
}
